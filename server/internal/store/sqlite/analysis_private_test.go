package sqlite

import (
	"errors"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
)

// Combined generation must never publish the joint part or let a follow-up consume it.
func TestPrivateReviewAndExplicitShare(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	run := func(uid string, q analysis.Request) analysis.State {
		t.Helper()
		state, err := d.Analysis(ctx, uid, "paid", q, m)
		must(t, err)
		return state
	}
	forbidden := func(uid string, q analysis.Request) {
		t.Helper()
		if _, err := d.Analysis(ctx, uid, "paid", q, m); !errors.Is(err, store.Forbidden) {
			t.Fatalf("expected forbidden, got %v", err)
		}
	}
	count := func(want int) {
		t.Helper()
		var n int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM bot_outbox").Scan(&n))
		if n != want {
			t.Fatalf("outbox %d", n)
		}
	}
	q := analysis.Request{Action: "private_preview", Month: "2026-12", Accounts: []string{"a", "both"}}
	p := run("a", q)
	if !p.PrivatePreview || p.Token == "" || strings.Contains(p.Preview, "自动发送") || strings.Contains(p.Preview, "secret-") || strings.Contains(p.Preview, "2026-12-20") || m.calls != 0 {
		t.Fatal("unsafe preview")
	}
	q.Action, q.Token = "confirm", p.Token
	if run("a", q).Message == "" || m.calls != 0 {
		t.Fatal("downgraded consent")
	}
	q.Action = "private_confirm"
	q.Details = true
	if run("a", q).Message == "" || m.calls != 0 {
		t.Fatal("details silently added")
	}
	q.Details = false
	got := run("a", q)
	if len(got.Reports) != 2 || m.calls != 2 {
		t.Fatal("missing reports")
	}
	partner := run("b", analysis.Request{})
	if len(partner.Reports)+len(partner.Tasks) != 0 {
		t.Fatal("partner can see a private report")
	}
	var joint string
	for _, r := range got.Reports {
		if !r.Private || !r.Owner || r.Published {
			t.Fatal("wrong audience")
		}
		if r.Shared {
			joint = r.ID
		}
		forbidden("a", analysis.Request{Action: "preview", ReportID: r.ID, Question: "追问"})
	}
	share := analysis.Request{Action: "share", ReportID: joint}
	forbidden("b", share)
	forbidden("b", analysis.Request{Action: "preview", ReportID: joint, Question: "追问"})
	count(0)
	// A duplicate confirmation (e.g. lost response) must not add another card.
	for range 2 {
		published := run("a", share)
		for _, r := range published.Reports {
			if r.Published != (r.ID == joint) {
				t.Fatal("wrong published state")
			}
		}
	}
	count(1)
	var card string
	must(t, d.db.QueryRowContext(ctx, "SELECT bot_card FROM messages WHERE bot_key IS NOT NULL").Scan(&card))
	if !strings.Contains(card, "123.43") || strings.Contains(card, "123.41") || strings.Contains(card, "secret-") {
		t.Fatal("wrong content shared")
	}
	if len(run("b", analysis.Request{}).Reports) != 0 {
		t.Fatal("shared more than answer")
	}
	if len(run("a", analysis.Request{Action: "delete", ReportID: joint}).Reports) != 1 {
		t.Fatal("private deletion")
	}
	forbidden("a", share)
}

// Server-side allowlist must apply to both the preview and the actual model call.
func TestPrivateReviewDetails(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	_, err := d.db.ExecContext(ctx, "UPDATE finance_transactions SET category='secret-shop' WHERE account_id='both'")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE finance_transactions SET category='还款本金' WHERE account_id='a'")
	must(t, err)
	q := analysis.Request{Action: "private_preview", Month: "2026-12", Accounts: []string{"a"}, Details: true}
	p, err := d.Analysis(ctx, "a", "paid", q, m)
	must(t, err)
	if p.Token != "" {
		t.Fatal("included principal")
	}
	q.Accounts = []string{"both"}
	p, err = d.Analysis(ctx, "a", "paid", q, m)
	must(t, err)
	if p.Token == "" || strings.Contains(p.Preview, "secret-") || !strings.Contains(p.Preview, "2026-12-20") {
		t.Fatal("unsafe detail preview")
	}
	q.Action, q.Token = "private_confirm", p.Token
	got, err := d.Analysis(ctx, "a", "paid", q, m)
	must(t, err)
	if len(got.Reports) != 1 || strings.Contains(got.Reports[0].Answer, "secret-") || !strings.Contains(got.Reports[0].Answer, "2026-12-20") {
		t.Fatal("unsafe model input")
	}
}

// A retry may join only the original audience, including when old clients remain installed.
func TestPrivateReviewRetryAndTesting(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	run := func(q analysis.Request) analysis.State {
		t.Helper()
		s, err := d.Analysis(ctx, "a", "paid", q, m)
		must(t, err)
		return s
	}
	q := analysis.Request{Action: "private_preview", Month: "2026-12", Accounts: []string{"a", "both"}}
	m.fail = 2
	q.Token = run(q).Token
	q.Action = "private_confirm"
	got := run(q)
	if len(got.Reports) != 1 {
		t.Fatal("partial generation")
	}
	d.now = d.now().Add(time.Minute).UTC
	retry := analysis.Request{Action: "preview", Month: q.Month, Accounts: []string{"both"}, RetryID: got.RequestID}
	if run(retry).Token != "" {
		t.Fatal("public retry accepted")
	}
	retry.Action = "private_preview"
	retry.Token = run(retry).Token
	retry.Action = "private_confirm"
	done := run(retry)
	if len(done.Reports) != 2 || done.Reports[0].GroupID != done.Reports[1].GroupID {
		t.Fatal("lost recovery")
	}
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM bot_outbox").Scan(&count))
	if count != 0 {
		t.Fatal("published retry")
	}
	_, err := d.db.ExecContext(ctx, "INSERT INTO finance_ai_test VALUES('a')")
	must(t, err)
	q.Action, q.Token = "private_preview", ""
	q.Token = run(q).Token
	q.Action = "private_confirm"
	isolated := run(q)
	if len(isolated.Reports) != 2 {
		t.Fatal("missing isolated report")
	}
	_, err = d.Analysis(ctx, "a", "paid", analysis.Request{Action: "share", ReportID: isolated.Reports[0].ID}, m)
	if !errors.Is(err, store.Forbidden) {
		t.Fatal("published test report")
	}
}

// v19 stored the ledger scope alone. Migration must preserve the original shared audience.
func TestPrivateReviewUpgrade(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	execute(t, d, m, "a", analysis.Request{Month: "2026-12", Accounts: []string{"a", "both"}})
	_, err := d.db.ExecContext(ctx, "ALTER TABLE finance_ai_groups DROP COLUMN private; PRAGMA user_version=19;")
	must(t, err)
	path := filepath.Join(t.TempDir(), "legacy.db")
	must(t, d.Backup(ctx, path))
	restored, err := Open(ctx, path, config.Config{Master: d.key})
	must(t, err)
	t.Cleanup(func() { must(t, restored.Close()) })
	partner, err := restored.Analysis(ctx, "b", "paid", analysis.Request{}, m)
	must(t, err)
	if len(partner.Reports) != 1 || partner.Reports[0].Private || !partner.Reports[0].Shared {
		t.Fatal("old audience changed")
	}
}
