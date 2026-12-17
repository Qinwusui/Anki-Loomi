package sqlite

import (
	"context"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestBotAnswerWithdrawal withdraws a selected source while the provider is working.
func TestBotAnswerWithdrawal(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male'; UPDATE finance_ai_config SET enabled=1,key_hash='paid'")
	must(t, err)
	var mid string
	must(t, d.Within(ctx, "b", true, func(g store.Group) error {
		key, e := uuid.NewV7()
		if e != nil {
			return e
		}
		row, _, e := g.Chat.Send(ctx, store.Message{ClientMsgID: key.String(), MsgType: "text", ContentMD: "周末去青竹公园"})
		if e == nil {
			mid = row["id"].(string)
		}
		return e
	}))
	provider := func(ctx context.Context, prompt string, images []string) (string, error) {
		if !strings.Contains(prompt, "青竹公园") {
			t.Fatal("missing source")
		}
		must(t, d.Within(ctx, "b", true, func(g store.Group) error { return g.Chat.Recall(ctx, mid) }))
		return "周末去青竹公园散步吧。", nil
	}
	q := bot.Request{ID: uuid.NewString(), Action: "ask", Couple: p.ID, Text: "/建议 周末怎么安排"}
	_, _, err = d.BotCommand(ctx, "a", "paid", q, provider)
	must(t, err)
	var answer string
	must(t, d.db.QueryRowContext(ctx, "SELECT bot_card FROM messages WHERE bot_card IS NOT NULL").Scan(&answer))
	if strings.Contains(answer, "青竹公园") || !strings.Contains(answer, "素材") {
		t.Error("stale response was not replaced")
	}
}

// TestBotJournalExpires covers inactive users and the exact seven-day cutoff.
func TestBotJournalExpires(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male'")
	must(t, err)
	start := d.now()
	q := bot.Request{ID: uuid.NewString(), Action: "ask", Couple: p.ID, Text: "/记账 个人餐饮 12元"}
	_, _, err = d.BotCommand(ctx, "a", "paid", q, nil)
	must(t, err)
	for _, step := range []struct {
		elapsed time.Duration
		want    int
	}{{7*24*time.Hour - time.Second, 2}, {7 * 24 * time.Hour, 0}} {
		d.now = func() time.Time { return start.Add(step.elapsed) }
		must(t, d.Expire(ctx))
		var n int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM bot_commands").Scan(&n))
		if n != step.want {
			t.Fatalf("after %s: got %d, want %d", step.elapsed, n, step.want)
		}
	}
}

// TestDailyLatestOnly preserves old drafts without reviving their schedules on deletion.
func TestDailyLatestOnly(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	run := sessions(t, d, &lifeProvider{})
	q := life.Request{Feature: life.Daily, Action: "generate"}
	old := run("a", q).Drafts[0].ID
	newest := run("b", q).Drafts[0].ID
	start := d.now()
	for day := 1; day <= 2; day++ {
		d.now = func() time.Time { return start.AddDate(0, 0, day) }
		must(t, d.ReleaseDaily(ctx))
		must(t, d.ReleaseDaily(ctx))
		var n int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM messages WHERE bot_card IS NOT NULL").Scan(&n))
		if n != 3 {
			t.Errorf("day %d: got %d cards, want two initial and one scheduled", day, n)
		}
		if day == 1 {
			run("b", life.Request{Action: "delete", ID: newest})
		}
	}
	var sent int
	must(t, d.db.QueryRowContext(ctx, "SELECT released_daily FROM life_drafts WHERE id=?", old).Scan(&sent))
	if sent != 0 {
		t.Error("superseded schedule still active")
	}
}

// TestDailyLatestOnUpgrade simulates two already running schedules from version 16.
func TestDailyLatestOnUpgrade(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	run := sessions(t, d, &lifeProvider{})
	q := life.Request{Feature: life.Daily, Action: "generate"}
	old := run("a", q).Drafts[0].ID
	newest := run("b", q).Drafts[0].ID
	_, err := d.db.ExecContext(ctx, "UPDATE life_drafts SET released_daily=1 WHERE id=?", old)
	must(t, err)
	path := filepath.Join(t.TempDir(), "existing.db")
	must(t, d.Backup(ctx, path))
	upgraded, err := Open(ctx, path, config.Config{Master: d.key})
	must(t, err)
	defer func() { must(t, upgraded.Close()) }()
	var only string
	must(t, upgraded.db.QueryRowContext(ctx, "SELECT group_concat(id) FROM life_drafts WHERE released_daily>0").Scan(&only))
	if only != newest {
		t.Fatal("upgrade must retain only the newest schedule")
	}
}
