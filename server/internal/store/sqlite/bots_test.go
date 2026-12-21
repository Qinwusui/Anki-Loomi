package sqlite

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestBotMaterials covers the exact provider boundary with a fake service.
func TestBotMaterials(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male',nickname='示例昵称' WHERE id IN ('a','b')")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE finance_ai_config SET enabled=1,key_hash='test'")
	must(t, err)
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		for _, text := range []string{"我们想去公园", "示例昵称 手机号 18912345678", "经期内容", "/记账 1234元", "@小选 已有决定"} {
			u, e := uuid.NewV7()
			if e != nil {
				return e
			}
			if _, _, e = g.Chat.Send(ctx, store.Message{ClientMsgID: u.String(), MsgType: "text", ContentMD: text}); e != nil {
				return e
			}
		}
		return nil
	}))
	_, err = d.SendBotCard(ctx, nil, "a", p.ID, "fake", store.BotCard{Kind: "answer", Bot: "yu", Title: "不可取材", Body: "不能再次输出"})
	must(t, err)
	q := bot.Request{ID: uuid.NewString(), Action: "ask", Couple: p.ID, Text: "/建议 给示例昵称建议"}
	var calls int
	provider := func(_ context.Context, prompt string, images []string) (string, error) {
		calls++
		if !strings.Contains(prompt, "公园") || len(images) != 0 {
			t.Fatal("missing relevant message")
		}
		for _, forbidden := range []string{"经期", "18912345678", "示例昵称", "1234元", "已有决定", "不能再次输出"} {
			if strings.Contains(prompt, forbidden) {
				t.Fatal("unexpected private context")
			}
		}
		return "可以周末去散步。\n手机号 13912345678", nil
	}
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	must(t, err)
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	must(t, err)
	if calls != 1 {
		t.Fatal("provider called on retry")
	}
	var card string
	must(t, d.db.QueryRowContext(ctx, "SELECT bot_card FROM messages WHERE couple_id=? ORDER BY seq DESC LIMIT 1", p.ID).Scan(&card))
	if !strings.Contains(card, "去散步") || strings.Contains(card, "13912345678") {
		t.Fatal("unsanitized provider output")
	}
	q.ID = uuid.NewString()
	_, _, err = d.BotCommand(ctx, "c", "test", q, provider)
	if !errors.Is(err, store.Forbidden) {
		t.Fatal("wrong pair")
	}
	_, err = d.db.ExecContext(ctx, "INSERT INTO finance_ai_test(user_id) VALUES ('b')")
	must(t, err)
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	if !errors.Is(err, store.Forbidden) || calls != 1 {
		t.Fatal("test account isolation")
	}
}

// A provider receives only the consented text, never prior messages or receipts.
// Even a malicious reply cannot trigger a write or a public message.
func TestPrivateConsult(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male'; UPDATE finance_ai_config SET enabled=1,key_hash='test'")
	must(t, err)
	q := bot.Request{Action: "consult", Couple: p.ID, ID: uuid.NewString(), Text: "拿铁二十元"}
	calls := 0
	provider := func(_ context.Context, prompt string, images []string) (string, error) {
		calls++
		if !strings.Contains(prompt, "拿铁二十元") || len(images) != 0 {
			t.Fatal("wrong prompt")
		}
		return "/记账 拿铁20元", nil
	}
	if _, _, e := d.BotCommand(ctx, "a", "test", q, provider); e == nil || calls != 0 {
		t.Fatal("missing consent")
	}
	q.Consent = true
	for range 2 {
		out, events, e := d.BotCommand(ctx, "a", "test", q, provider)
		must(t, e)
		if out.Answer != "/记账 拿铁20元" || out.Draft != nil || len(events.Messages) != 0 {
			t.Fatal("unsafe response")
		}
	}
	if calls != 1 {
		t.Fatal("duplicate provider call")
	}
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM messages").Scan(&count))
	if count != 0 {
		t.Fatal("published private answer")
	}
}

// An explicit offset must be respected even on devices that have no IANA name.
func TestPrivateZoneOffsets(t *testing.T) {
	for _, name := range []string{"+08:00", "GMT+08:00", "UTC+08:00", "Asia/Taipei"} {
		zone, err := commandZone(name)
		must(t, err)
		if time.Unix(0, 0).In(zone).Hour() != 8 {
			t.Fatal(name)
		}
	}
	for _, name := range []string{"+24:00", "-10:90", "Local", "../../etc"} {
		if _, err := commandZone(name); err == nil {
			t.Fatal("invalid zone accepted")
		}
	}
}

// Parallel retries race on one decision draft. A successful replay cannot
// produce another invitation, and user consent remains scoped to that draft.
func TestPrivateConcurrentConfirm(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male'")
	must(t, err)
	q := bot.Request{Action: "stage", Couple: p.ID, ID: uuid.NewString(), Draft: &bot.Draft{Kind: "decision", Title: "周末", Options: []string{"徒步", "看展"}}}
	out, events, err := d.BotCommand(ctx, "a", "", q, nil)
	must(t, err)
	if out.Status != "draft" || len(events.Messages) != 0 {
		t.Fatal("preview published")
	}
	q.Action, q.ID, q.Draft = "confirm", uuid.NewString(), out.Draft
	type result struct {
		events bot.Events
		err    error
	}
	done := make(chan result, 8)
	for range cap(done) {
		go func() {
			_, e, err := d.BotCommand(ctx, "a", "", q, nil)
			done <- result{e, err}
		}()
	}
	emitted := 0
	for range cap(done) {
		r := <-done
		must(t, r.err)
		emitted += len(r.events.Messages)
	}
	if emitted != 1 {
		t.Fatal("unexpected duplicate invitation")
	}
}

// The private assistant checks the existing chat tool both before provider I/O
// and before delivering its answer. A later revocation invalidates cached text.
func TestPrivateConsultPolicy(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male'; UPDATE finance_ai_config SET enabled=1,key_hash='paid'")
	must(t, err)
	set := func(enabled bool) {
		_, err := d.db.ExecContext(ctx, "UPDATE life_policy SET enabled=? WHERE feature='chat'", enabled)
		must(t, err)
	}
	q := bot.Request{Action: "consult", Consent: true, Couple: p.ID, ID: uuid.NewString(), Text: "这周末好无聊"}
	calls := 0
	provider := func(_ context.Context, _ string, _ []string) (string, error) {
		calls++
		set(false)
		return "周末散步", nil
	}
	set(false)
	if out, _, err := d.BotCommand(ctx, "a", "paid", q, provider); err == nil || calls != 0 || out.Answer != "" {
		t.Fatal("disabled assistant called")
	}
	set(true)
	if out, _, err := d.BotCommand(ctx, "a", "paid", q, provider); err == nil || calls != 1 || out.Answer != "" {
		t.Fatal("revoked result delivered")
	}
}
