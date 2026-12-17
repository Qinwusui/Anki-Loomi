package sqlite

import (
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"strings"
	"testing"
	"time"
)

// TestLifeAutomaticCards isolates chat snapshots from personal notes and future questions.
func TestLifeAutomaticCards(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	run := sessions(t, d, &lifeProvider{})
	count := func(want int) {
		t.Helper()
		var total int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM messages WHERE bot_card IS NOT NULL").Scan(&total))
		if total != want {
			t.Fatalf("want %d cards, got %d", want, total)
		}
	}
	surprise := run("a", life.Request{Feature: life.Surprise, Action: "generate", Text: "保密材料"}).Drafts[0]
	run("a", life.Request{Action: "save", ID: surprise.ID, Note: "private"})
	run("a", life.Request{Action: "delete", ID: surprise.ID})
	count(1)
	state := run("a", life.Request{Feature: life.Daily, Action: "generate"})
	if len(state.Drafts) != 1 || len(state.Drafts[0].Items) != 1 || !state.AutoChat {
		t.Fatal("daily locked items disclosed")
	}
	for _, source := range state.Sources {
		if source.Kind == "message" {
			t.Fatal("included robot output as ordinary conversation")
		}
	}
	count(2)
	must(t, d.ReleaseDaily(ctx))
	count(2)
	execute(t, d, m, "a", analysis.Request{Month: "2026-12", Accounts: []string{"a", "both"}})
	count(4)
	next := d.now().Add(24 * time.Hour)
	d.now = func() time.Time { return next }
	must(t, d.ReleaseDaily(ctx))
	must(t, d.ReleaseDaily(ctx))
	count(5)
	_, e := d.db.ExecContext(ctx, "INSERT INTO finance_ai_test VALUES('a')")
	must(t, e)
	run("a", life.Request{Action: "generate", Feature: life.Memoir})
	execute(t, d, m, "a", analysis.Request{Month: "2026-12", Accounts: []string{"a"}})
	count(5)
	var all string
	must(t, d.db.QueryRowContext(ctx, "SELECT group_concat(bot_card) FROM messages").Scan(&all))
	if strings.Contains(all, "保密材料") || strings.Contains(all, "private") || strings.Contains(all, "secret-") || strings.Count(all, "今日问题") != 2 {
		t.Fatal("private fields or locked prompts leaked")
	}
}

// TestLifeEntryCards never discloses personal items in a mixed receipt.
func TestLifeEntryCards(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	state := sessions(t, d, &lifeProvider{})("a", life.Request{Action: "generate", Feature: life.Receipt, Text: "午餐"})
	var before int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM messages").Scan(&before))
	if before != 0 {
		t.Fatal("published a receipt before approval")
	}
	for range 2 {
		_, e := d.LifeEntries(ctx, "a", state.Drafts[0].ID, []store.Transaction{
			{AccountID: "a", TxType: "expense", AmountCents: 9999, Category: "个人", Note: "private"},
			{AccountID: "both", TxType: "income", AmountCents: 1234, Category: "工资", Note: "private"},
		})
		must(t, e)
	}
	var marked int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM bot_batch_entries").Scan(&marked))
	if marked != 1 {
		t.Fatal("shared receipt not excluded from digest")
	}
	var all string
	must(t, d.db.QueryRowContext(ctx, "SELECT group_concat(bot_card) FROM messages").Scan(&all))
	if strings.Contains(all, "private") || strings.Contains(all, "99.99") || strings.Contains(all, "12.34") || strings.Count(all, "transaction") != 1 {
		t.Fatal("duplicate or personal entry in chat")
	}
	var cid, tid string
	must(t, d.db.QueryRowContext(ctx, "SELECT couple_id,json_extract(bot_card,'$.source_id') FROM messages").Scan(&cid, &tid))
	link := store.ChatLink{Couple: cid, Source: "transaction", ID: tid}
	rows, e := d.ChatLinks(ctx, "b", link)
	must(t, e)
	if len(rows) != 1 || !strings.Contains(rows[0]["label"].(string), "12.34") {
		t.Fatal("shared amount unavailable")
	}
	_, e = d.db.ExecContext(ctx, "DELETE FROM finance_transactions WHERE id=?", tid)
	must(t, e)
	rows, e = d.ChatLinks(ctx, "b", link)
	must(t, e)
	if len(rows) != 0 {
		t.Fatal("deleted receipt still visible")
	}
}

// TestSharedBatchLookup verifies the live projection even after the first source is deleted.
func TestSharedBatchLookup(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	state := sessions(t, d, &lifeProvider{})("a", life.Request{Action: "generate", Feature: life.Receipt, Text: "午餐"})
	p, err := d.LifeEntries(ctx, "a", state.Drafts[0].ID, []store.Transaction{
		{AccountID: "both", TxType: "expense", AmountCents: 1532, Category: "水果"},
		{AccountID: "both", TxType: "expense", AmountCents: 405, Category: "车费"},
	})
	must(t, err)
	var id string
	must(t, d.db.QueryRowContext(ctx, "SELECT json_extract(bot_card,'$.source_id') FROM messages WHERE json_extract(bot_card,'$.source')='transaction_batch'").Scan(&id))
	q := store.ChatLink{Couple: p.ID, Source: "transaction_batch", ID: id}
	rows, err := d.ChatLinks(ctx, "b", q)
	must(t, err)
	if len(rows) != 1 || !strings.Contains(rows[0]["detail"].(string), "15.32") || !strings.Contains(rows[0]["detail"].(string), "4.05") {
		t.Fatal("batch details missing")
	}
	_, err = d.db.ExecContext(ctx, "DELETE FROM finance_transactions WHERE id=?", id)
	must(t, err)
	rows, err = d.ChatLinks(ctx, "b", q)
	must(t, err)
	if len(rows) != 1 || strings.Contains(rows[0]["detail"].(string), "15.32") || !strings.Contains(rows[0]["detail"].(string), "4.05") {
		t.Fatal("stale batch detail")
	}
}

// TestDailyMidnight verifies the day boundary, day 30 and lack of legacy backfill.
func TestDailyMidnight(t *testing.T) {
	d, _ := book(t)
	run := sessions(t, d, &lifeProvider{})
	ctx := t.Context()
	start := d.now()
	state := run("a", life.Request{Feature: life.Daily, Action: "generate"})
	key := state.Drafts[0].ID
	for _, step := range []struct {
		elapsed time.Duration
		day     int
	}{
		{59 * time.Second, 1}, {time.Minute, 2}, {time.Minute + 24*time.Hour - time.Second, 2},
		{time.Minute + 24*time.Hour, 3}, {time.Minute + 28*24*time.Hour, 30}, {31 * 24 * time.Hour, 30},
	} {
		t.Run(step.elapsed.String(), func(t *testing.T) {
			d.now = func() time.Time { return start.Add(step.elapsed) }
			must(t, d.ReleaseDaily(ctx))
			var day int
			must(t, d.db.QueryRowContext(ctx, "SELECT released_daily FROM life_drafts WHERE id=?", key).Scan(&day))
			if day != step.day {
				t.Fatalf("day %d want %d", day, step.day)
			}
		})
	}
	_, e := d.db.ExecContext(ctx, "UPDATE life_drafts SET released_daily=0,created=? WHERE id=?", d.now().Add(-24*time.Hour).Unix(), key)
	must(t, e)
	must(t, d.ReleaseDaily(ctx))
	var day int
	must(t, d.db.QueryRowContext(ctx, "SELECT released_daily FROM life_drafts WHERE id=?", key).Scan(&day))
	if day != 0 {
		t.Fatal("legacy batch backfilled")
	}
}

// TestLifeSanitizedPreview verifies both participants' nicknames and high-risk rows
// are withheld, including passive chat sources and typed free-form input.
func TestLifeSanitizedPreview(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	m := &lifeProvider{}
	run := sessions(t, d, m)
	_, err := d.db.ExecContext(ctx, "UPDATE users SET nickname=CASE WHEN id='a' THEN '春日' ELSE '晚归' END")
	must(t, err)
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at) VALUES('m',?,'b','m',1,'text','晚归说 13912345678',?)", pair.ID, d.now().Unix())
	must(t, err)
	got := run("a", life.Request{Action: "generate", Feature: life.Chat, IDs: []string{"m"}, Text: "春日说去赏花\n病历示例"})
	if len(got.Drafts) != 1 || !strings.Contains(m.seen, "去赏花") {
		t.Fatal("lost useful context")
	}
	for _, s := range []string{"春日", "晚归", "13912345678", "病历示例"} {
		if strings.Contains(m.seen, s) {
			t.Fatal("sent unredacted context")
		}
	}
}
