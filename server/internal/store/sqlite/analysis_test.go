package sqlite

import (
	"context"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
)

// spyModel simulates the provider boundary without sending any data.
type spyModel struct {
	calls, fail int
	before      func()
}

func (s *spyModel) Generate(_ context.Context, data []insights.Summary, question string) (string, error) {
	s.calls++
	if s.before != nil {
		f := s.before
		s.before = nil
		f()
	}
	if s.fail == s.calls {
		return "", errors.New("provider unavailable")
	}
	return data[0].Preview() + " 回答 " + question, nil
}

// book creates two personal accounts and one shared account with distinct amounts.
func book(t *testing.T) (*DB, *spyModel) {
	t.Helper()
	d := fixture(t)
	ctx := t.Context()
	d.now = func() time.Time { return time.Date(2026, 12, 20, 15, 59, 0, 0, time.UTC) }
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	_, e = d.db.ExecContext(ctx, "UPDATE finance_ai_config SET enabled=1,key_hash='paid'")
	must(t, e)
	for i, account := range []string{"a", "b", "both"} {
		var owner any = account
		pool := "personal"
		if i == 2 {
			owner = nil
			pool = "shared"
		}
		_, e = d.db.ExecContext(ctx, "INSERT INTO finance_accounts(id,couple_id,owner_user_id,pool_type,name,currency,created_by) VALUES(?,?,?,?,?,'CNY','a')", account, p.ID, owner, pool, "secret-name")
		must(t, e)
		_, e = d.db.ExecContext(ctx, "INSERT INTO finance_transactions(id,couple_id,account_id,pool_type,operator_id,tx_type,amount_cents,category,note,occurred_at,created_at) VALUES(?,?,?,?,'a','expense',?,'餐饮','secret-note',?,?)", id(), p.ID, account, pool, 12341+i, d.now().Unix()-300, d.now().Unix()-300)
		must(t, e)
	}
	return d, &spyModel{}
}

// execute performs a fresh preview before each explicitly authorized request.
func execute(t *testing.T, d *DB, m *spyModel, uid string, q analysis.Request) analysis.State {
	t.Helper()
	q.Action = "preview"
	s, e := d.Analysis(t.Context(), uid, "paid", q, m)
	must(t, e)
	if s.Token == "" {
		t.Fatalf("no preview %s", s.Message)
	}
	q.Action = "confirm"
	q.Token = s.Token
	s, e = d.Analysis(t.Context(), uid, "paid", q, m)
	must(t, e)
	return s
}

func TestAnalysisSharingLimitsAndHistory(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	run := func(uid string, q analysis.Request) analysis.State {
		t.Helper()
		s, e := d.Analysis(ctx, uid, "paid", q, m)
		must(t, e)
		return s
	}
	q := analysis.Request{Month: "2026-12", Accounts: []string{"a", "both"}}
	s := execute(t, d, m, "a", q)
	if len(s.Reports) != 2 || s.MineAvailable || s.SharedAvailable || m.calls != 2 {
		t.Fatalf("combined report %s", s.Message)
	}
	b := run("b", analysis.Request{})
	if len(b.Reports) != 1 || !b.MineAvailable || b.SharedAvailable || !b.Reports[0].Shared || strings.Contains(b.Reports[0].Answer, "123.41") {
		t.Fatal("private data or quota leaked")
	}
	shared := b.Reports[0].ID
	private := s.Reports[0].ID
	if private == shared {
		private = s.Reports[1].ID
	}
	ask := analysis.Request{ReportID: private, Question: "个人支出变化", Combined: true}
	execute(t, d, m, "a", ask)
	b = execute(t, d, m, "b", analysis.Request{ReportID: shared, Question: "共同消费趋势"})
	if b.Reports[0].Remaining != 0 || len(b.Reports[0].Questions) != 1 || strings.Contains(b.Reports[0].Questions[0].Answer, "个人支出变化") {
		t.Fatal("question isolation or group quota")
	}
	run("b", analysis.Request{Action: "delete_question", QuestionID: b.Reports[0].Questions[0].ID})
	ask.Action = "preview"
	if run("a", ask).Token != "" {
		t.Fatal("question deletion refunded quota")
	}
	del := analysis.Request{Action: "delete", ReportID: shared}
	if !run("a", del).Reports[0].PendingDelete && !run("a", del).Reports[1].PendingDelete {
		t.Fatal("no confirmation")
	}
	if r := run("b", del); len(r.Reports) != 0 || r.SharedAvailable {
		t.Fatal("shared delete refunded quota")
	}
	d.now = func() time.Time { return time.Date(2026, 12, 20, 16, 0, 0, 0, time.UTC) }
	a := run("a", analysis.Request{})
	if !a.MineAvailable || !a.SharedAvailable || a.Reports[0].Remaining != 0 {
		t.Fatal("Monday Beijing reset")
	}
	_, e := d.db.ExecContext(ctx, "UPDATE couples SET status='archived'")
	must(t, e)
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM finance_ai_reports").Scan(&n))
	if n != 0 {
		t.Fatal("archive retained reports")
	}
}

// No client can expand preview consent or analyze a partner's personal account.
func TestAnalysisConsentPartialFailureAndTestMode(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	run := func(q analysis.Request) analysis.State {
		t.Helper()
		s, e := d.Analysis(ctx, "a", "paid", q, m)
		must(t, e)
		return s
	}
	q := analysis.Request{Action: "preview", Month: "2026-12", Accounts: []string{"b"}}
	if _, e := d.Analysis(ctx, "a", "paid", q, m); !errors.Is(e, store.Forbidden) {
		t.Fatalf("unauthorized scope: %v", e)
	}
	q.Accounts = []string{"a", "both"}
	if state, e := d.Analysis(ctx, "a", "changed-key", q, m); e != nil || state.Enabled || state.Token != "" {
		t.Fatal("key change bypass")
	}
	p := run(q)
	if p.Token == "" || strings.Contains(p.Preview, "secret-") {
		t.Fatal("unsafe preview")
	}
	q.Action = "confirm"
	q.Token = p.Token
	q.Details = true
	if s := run(q); s.Message == "" || m.calls != 0 {
		t.Fatal("upgraded consent")
	}
	q.Details = false
	m.before = func() {
		if retry := run(q); retry.Message == "" || m.calls != 1 {
			t.Fatal("concurrent generation")
		}
	}
	m.fail = 2
	state := run(q)
	if len(state.Reports) != 1 || state.MineAvailable || !state.SharedAvailable || m.calls != 2 {
		t.Fatalf("partial result %s", state.Message)
	}
	run(q)
	if m.calls != 2 {
		t.Fatal("replay")
	}
	now := d.now().Add(2 * time.Minute)
	d.now = func() time.Time { return now.Add(-90 * time.Second) }
	q.Accounts = []string{"both"}
	s := execute(t, d, m, "a", q)
	if len(s.Reports) != 2 || s.Reports[0].GroupID != s.Reports[1].GroupID || m.calls != 3 {
		t.Fatal("failed scope did not rejoin group")
	}
	_, e := d.db.ExecContext(ctx, "INSERT INTO finance_ai_test VALUES('a')")
	must(t, e)
	for range 2 {
		execute(t, d, m, "a", q)
	}
	if s := run(analysis.Request{}); !s.Testing || len(s.Reports) != 2 || s.Reports[0].Remaining != -1 {
		t.Fatal("test mode not isolated")
	}
	b, e := d.Analysis(ctx, "b", "paid", analysis.Request{}, m)
	must(t, e)
	if len(b.Reports) != 1 || b.SharedAvailable {
		t.Fatal("test mode changed normal shared state")
	}
	_, e = d.db.ExecContext(ctx, "DELETE FROM finance_ai_test")
	must(t, e)
	if s := run(analysis.Request{}); s.Testing || s.SharedAvailable || s.MineAvailable || len(s.Reports) != 2 {
		t.Fatal("official history not restored")
	}
}

// countedModel is safe to call from both participants in the same test.
type countedModel struct{ calls atomic.Int32 }

func (m *countedModel) Generate(ctx context.Context, _ []insights.Summary, _ string) (string, error) {
	m.calls.Add(1)
	return "本月共同账单", ctx.Err()
}

// TestAnalysisConcurrentPartners submits two independent, valid consents for the same allowance.
func TestAnalysisConcurrentPartners(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	var m countedModel
	var wg sync.WaitGroup
	start := make(chan struct{})
	for _, uid := range []string{"a", "b"} {
		q := analysis.Request{Action: "preview", Month: "2026-12", Accounts: []string{"both"}}
		p, e := d.Analysis(ctx, uid, "paid", q, &m)
		must(t, e)
		if p.Token == "" {
			t.Fatal("missing consent")
		}
		q.Token = p.Token
		q.Action = "confirm"
		wg.Go(func() {
			defer func() {
				if e := recover(); e != nil {
					t.Errorf("concurrent analysis panicked: %v", e)
				}
			}()
			select {
			case <-ctx.Done():
				return
			case <-start:
			}
			if _, err := d.Analysis(ctx, uid, "paid", q, &m); err != nil {
				t.Errorf("confirmation: %v", err)
			}
		})
	}
	close(start)
	wg.Wait()
	if m.calls.Load() != 1 {
		t.Fatal("duplicate paid call")
	}
	for _, uid := range []string{"a", "b"} {
		s, e := d.Analysis(ctx, uid, "paid", analysis.Request{}, &m)
		must(t, e)
		if s.SharedAvailable || !s.MineAvailable || len(s.Reports) != 1 {
			t.Fatal("inconsistent shared allowance")
		}
	}
}

// TestAnalysisDetailLifetime prevents details authorized once being resent on later questions.
func TestAnalysisDetailLifetime(t *testing.T) {
	d, m := book(t)
	ctx := t.Context()
	q := analysis.Request{Action: "preview", Month: "2026-12", Accounts: []string{"a"}, Details: true}
	p, e := d.Analysis(ctx, "a", "paid", q, m)
	must(t, e)
	if !strings.Contains(p.Preview, "2026-12-20") {
		t.Fatal("missing detail preview")
	}
	state := execute(t, d, m, "a", q)
	follow := analysis.Request{Action: "preview", ReportID: state.Reports[0].ID, Question: "哪些分类可节省？"}
	brief, e := d.Analysis(ctx, "a", "paid", follow, m)
	must(t, e)
	if brief.Token == "" || strings.Contains(brief.Preview, "2026-12-20") {
		t.Fatal("details retained without approval")
	}
	follow.Details = true
	full, e := d.Analysis(ctx, "a", "paid", follow, m)
	must(t, e)
	if !strings.Contains(full.Preview, "2026-12-20") {
		t.Fatal("follow-up omitted authorized details")
	}
	_, e = d.db.ExecContext(ctx, "DELETE FROM finance_transactions WHERE account_id='a'")
	must(t, e)
	follow.Action = "confirm"
	follow.Token = full.Token
	changed, e := d.Analysis(ctx, "a", "paid", follow, m)
	must(t, e)
	if changed.Message == "" || m.calls != 1 {
		t.Fatal("snapshot changed after preview")
	}
}

// TestFollowupContext distinguishes the original summary interpretation from user-entered questions.
func TestFollowupContext(t *testing.T) {
	d, m := book(t)
	s := execute(t, d, m, "a", analysis.Request{Month: "2026-12", Accounts: []string{"a", "both"}})
	for _, r := range s.Reports {
		p, err := d.Analysis(t.Context(), "a", "paid", analysis.Request{Action: "preview", ReportID: r.ID, Question: "如何落实这条建议？"}, m)
		must(t, err)
		if !strings.Contains(p.Preview, "回答") || r.Shared && strings.Contains(p.Preview, "123.41") {
			t.Fatal("missing or unscoped report context")
		}
	}
}
