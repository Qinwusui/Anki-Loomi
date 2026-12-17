package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"testing"
	"time"

	"com.anki.loomi/server/internal/aitask"
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/life"
)

// scriptedReview tracks exactly which sides reached the provider.
type scriptedReview struct {
	calls int
	run   func(int) error
}

func (m *scriptedReview) Generate(ctx context.Context, _ []insights.Summary, _ string) (string, error) {
	m.calls++
	if err := m.run(m.calls); err != nil {
		return "", err
	}
	return "分析", ctx.Err()
}

func TestAIRecoveryAndIsolation(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	client, disconnect := context.WithCancel(ctx)
	defer disconnect()
	q := analysis.Request{Action: "preview", Accounts: []string{"a", "both"}, Month: "2026-12"}
	m := &scriptedReview{}
	run := func(uid string, q analysis.Request) analysis.State {
		t.Helper()
		v, err := d.Analysis(ctx, uid, "paid", q, m)
		must(t, err)
		return v
	}
	p := run("a", q)
	status := analysis.Request{Action: "status", RequestID: p.RequestID}
	if p.RequestID == "" || p.RequestID == p.Token || len(run("a", status).Tasks) != 0 {
		t.Fatal("preview is not an admitted request")
	}
	m.run = func(n int) error {
		if n == 1 {
			disconnect()
		}
		if n == 2 {
			return aitask.ErrRetry
		}
		return nil
	}
	waits := 0
	d.waitRetry = func(context.Context) error {
		waits++
		parts := run("a", status).Tasks[0].Parts
		if parts[0].Status != aitask.Done || parts[1].Status != aitask.Pending || parts[1].Accounts[0] != "both" {
			t.Fatal("missing partial progress")
		}
		return nil
	}
	q.Action = "confirm"
	q.Token = p.Token
	result, err := d.Analysis(client, "a", "paid", q, m)
	must(t, err)
	if waits != 1 || m.calls != 3 || len(result.Reports) != 2 || result.Tasks[0].Parts[1].ResultID == "" {
		t.Fatal("failed side was not retried exactly once")
	}
	if len(run("b", status).Tasks) != 0 || len(run("b", analysis.Request{}).Reports) != 1 {
		t.Fatal("shared report exposed initiator's task")
	}
	_, err = d.db.ExecContext(ctx, "INSERT INTO finance_ai_test VALUES('a')")
	must(t, err)
	if len(run("a", status).Tasks) != 0 {
		t.Fatal("task crossed modes")
	}
	_, err = d.db.ExecContext(ctx, "DELETE FROM finance_ai_test")
	must(t, err)
	if len(run("a", analysis.Request{}).Tasks) != 1 {
		t.Fatal("missing recovery inbox")
	}
	run("a", analysis.Request{Action: "ack", RequestID: p.RequestID})
	if len(run("a", analysis.Request{}).Tasks) != 0 || len(run("a", status).Tasks) != 1 {
		t.Fatal("ack should only dismiss inbox entry")
	}
	now := d.now().Add(7 * 24 * time.Hour)
	d.now = func() time.Time { return now }
	must(t, d.Expire(ctx))
	if len(run("a", status).Tasks) != 0 || len(run("a", analysis.Request{}).Reports) != 2 {
		t.Fatal("task expiry affected report history")
	}
}

func TestAIBillRetryDecisions(t *testing.T) {
	for _, tc := range []struct {
		name   string
		err    error
		calls  int
		status aitask.Status
	}{
		{"expired transport", context.DeadlineExceeded, 1, aitask.Unknown},
		{"lost response", aitask.ErrUnknown, 1, aitask.Unknown},
		{"refused", insights.ErrProvider, 1, aitask.Failed},
		{"retry once", aitask.ErrRetry, 2, aitask.Failed},
	} {
		t.Run(tc.name, func(t *testing.T) {
			d, _ := book(t)
			d.waitRetry = func(context.Context) error { return nil }
			m := &scriptedReview{run: func(int) error { return tc.err }}
			q := analysis.Request{Action: "preview", Accounts: []string{"a"}, Month: "2026-12"}
			p, err := d.Analysis(t.Context(), "a", "paid", q, m)
			must(t, err)
			q.Action = "confirm"
			q.Token = p.Token
			got, err := d.Analysis(t.Context(), "a", "paid", q, m)
			must(t, err)
			if m.calls != tc.calls || got.Tasks[0].Parts[0].Status != tc.status || len(got.Reports) != 0 {
				t.Fatal("unexpected retry or disposition")
			}
		})
	}
}

type retryLife struct{ calls int }

func (m *retryLife) Generate(ctx context.Context, _ life.Feature, _ string, _ []string) (life.Output, error) {
	m.calls++
	if m.calls == 1 {
		return life.Output{}, aitask.ErrRetry
	}
	return life.Output{Title: "标题", Body: "正文"}, ctx.Err()
}

func TestAILifeRetryCancellationAndPolicy(t *testing.T) {
	for _, action := range []string{"success", "cancel", "policy", "expired"} {
		t.Run(action, func(t *testing.T) {
			d, _ := book(t)
			base := d.now().Add(-time.Hour)
			d.now = func() time.Time { return base }
			m := &retryLife{}
			run := func(q life.Request) life.State {
				t.Helper()
				v, err := d.Life(t.Context(), "a", "paid", q, m, nil)
				must(t, err)
				return v
			}
			q := life.Request{Action: "preview", Feature: life.Wish, Text: "去海边"}
			p := run(q)
			d.waitRetry = func(ctx context.Context) error {
				switch action {
				case "cancel":
					run(life.Request{Action: "cancel", RequestID: p.RequestID})
					if !errors.Is(ctx.Err(), context.Canceled) {
						t.Fatal("provider context still active")
					}
				case "policy":
					_, err := d.LifeSettings(ctx, "paid", &life.Policy{Feature: life.Wish, Enabled: false})
					must(t, err)
				case "expired":
					// Simulate confirmation at the end of the original preview's lifetime.
					now := d.now().Add(30 * time.Second)
					d.now = func() time.Time { return now }
				}
				return ctx.Err()
			}
			if action == "expired" {
				now := d.now().Add(580 * time.Second)
				d.now = func() time.Time { return now }
			}
			q.Action = "confirm"
			q.Token = p.Token
			got := run(q)
			if len(got.Tasks) != 1 {
				t.Fatal("expected exactly one accepted request")
			}
			task := got.Tasks[0].Parts[0]
			if action == "success" {
				if m.calls != 2 || len(got.Drafts) != 1 || task.ResultID != got.Drafts[0].ID || task.Status != aitask.Done {
					t.Fatal("missing recovered draft")
				}
			} else if m.calls != 1 || len(got.Drafts) != 0 || task.Status == aitask.Done {
				t.Fatal("second call despite cancellation or changed policy")
			}
			if action == "cancel" {
				q.Action = "preview"
				q.Token = ""
				next := run(q)
				q.Action = "confirm"
				q.Token = next.Token
				if run(q).Message != errLifeBusy.Error() || m.calls != 1 {
					t.Fatal("cancel erased cooldown")
				}
			}
			if action == "cancel" && task.Status != aitask.Cancelled {
				t.Fatal("cancel status lost")
			}
		})
	}
}

// A small cancel POST may reach the server before the original photo upload.
func TestAIEarlyCancel(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	q := life.Request{Action: "preview", Feature: life.Wish, Text: "去看海"}
	p := run("a", q)
	run("a", life.Request{Action: "cancel", RequestID: p.RequestID})
	q.Action = "confirm"
	q.Token = p.Token
	got := run("a", q)
	if m.calls != 0 || got.Message != errTaskCancelled.Error() || len(got.Drafts) != 0 {
		t.Fatal("late confirmation accepted")
	}
	q.Action = "generate"
	if len(run("a", q).Drafts) != 1 || m.calls != 1 {
		t.Fatal("early cancellation blocked an unrelated request")
	}
}

func TestAIRevokeKeyDuringCooldown(t *testing.T) {
	d, _ := book(t)
	m := &retryLife{}
	ctx := t.Context()
	d.waitRetry = func(ctx context.Context) error {
		must(t, d.Save(ctx, config.Settings{DecisionKey: crypto.Opaque(), Weather: "open-meteo", SMTPPort: 587, TURNPort: 3478, TLS: 5349}))
		return nil
	}
	q := life.Request{Action: "preview", Feature: life.Wish, Text: "看海"}
	p, err := d.Life(ctx, "a", "paid", q, m, nil)
	must(t, err)
	q.Action = "confirm"
	q.Token = p.Token
	got, err := d.Life(ctx, "a", "paid", q, m, nil)
	must(t, err)
	if m.calls != 1 || got.Enabled || len(got.Drafts) > 0 {
		t.Fatal("old key allowed after rotation")
	}
}

func TestAIQuestionDeletedDuringCall(t *testing.T) {
	d, m := book(t)
	saved := execute(t, d, m, "a", analysis.Request{Accounts: []string{"a"}, Month: "2026-12"})
	key := saved.Reports[0].ID
	m.before = func() {
		_, err := d.Analysis(t.Context(), "a", "paid", analysis.Request{Action: "delete", ReportID: key}, nil)
		must(t, err)
	}
	out := execute(t, d, m, "a", analysis.Request{ReportID: key, Question: "明细"})
	if len(out.Reports) != 0 || out.Tasks[0].Parts[0].Status != aitask.Cancelled {
		t.Fatal("deleted target still pending")
	}
}

// Upgrade an actual v14 schema with existing usage, a disabled feature, a consumed
// weekly slot and a live cooldown. Only the old quota restriction should disappear.
func TestAIUpgrade14(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "v14.db")
	db, err := sql.Open("sqlite", path)
	must(t, err)
	t.Cleanup(func() { must(t, db.Close()) })
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006, migration007, migration008, migration009, migration010, migration011, migration012, migration013, migration014} {
		_, err = db.ExecContext(ctx, migration)
		must(t, err)
	}
	_, err = db.ExecContext(ctx, `UPDATE life_policy SET enabled=0 WHERE feature='date';
 INSERT INTO life_calls(token,feature,scope,testing,created,status) VALUES('t','review','pair:a',0,1,'done');
 INSERT INTO finance_ai_slots(slot,until_at,holder) VALUES('a',10,'used'),('100:mine:b',10,'cooling')`)
	must(t, err)
	must(t, db.Close())
	d, err := Open(ctx, path, config.Config{})
	must(t, err)
	t.Cleanup(func() { must(t, d.Close()) })
	var kept bool
	must(t, d.db.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM life_calls)=1 AND
 (SELECT enabled FROM life_policy WHERE feature='date')=0 AND
 (SELECT count(*) FROM finance_ai_slots WHERE holder='used')=0 AND
 (SELECT count(*) FROM finance_ai_slots WHERE holder='cooling' AND slot='mine:b')=1`).Scan(&kept))
	if !kept {
		t.Fatal("migration damaged usage, enablement or cooldown")
	}
}

// Cancelling a scheduled retry must not turn a failed request into a free pass.
func TestAICancelPreservesCooldown(t *testing.T) {
	d, _ := book(t)
	m := &scriptedReview{run: func(int) error { return aitask.ErrRetry }}
	run := func(q analysis.Request) analysis.State {
		t.Helper()
		s, err := d.Analysis(t.Context(), "a", "paid", q, m)
		must(t, err)
		return s
	}
	q := analysis.Request{Action: "preview", Accounts: []string{"a"}, Month: "2026-12"}
	p := run(q)
	d.waitRetry = func(ctx context.Context) error {
		run(analysis.Request{Action: "cancel", RequestID: p.RequestID})
		return ctx.Err()
	}
	q.Action = "confirm"
	q.Token = p.Token
	if run(q).Tasks[0].Parts[0].Status != aitask.Cancelled {
		t.Fatal("cancellation not recorded")
	}
	q.Action = "preview"
	q.Token = ""
	next := run(q)
	q.Action = "confirm"
	q.Token = next.Token
	if run(q).Message != errBusy.Error() || m.calls != 1 {
		t.Fatal("cancel erased failure cooldown")
	}
}

// Confirm multiple fresh requests in the same week, then continue the same report next week.
func TestAIUnlimitedProduction(t *testing.T) {
	d, m := book(t)
	run := sessions(t, d, &lifeProvider{})
	for range 3 {
		got := run("a", life.Request{Action: "generate", Feature: life.Review, Period: "week"})
		if len(got.Tasks) != 1 || got.Tasks[0].Parts[0].Status != aitask.Done {
			t.Fatal("review capped")
		}
	}
	q := analysis.Request{Month: "2026-12", Accounts: []string{"a", "both"}}
	execute(t, d, m, "a", q)
	second := execute(t, d, m, "a", q)
	if len(second.Reports) != 4 || m.calls != 4 {
		t.Fatal("repeated combined analysis blocked")
	}
	ask := analysis.Request{ReportID: second.Reports[0].ID, Question: "给个建议"}
	for range 3 {
		execute(t, d, m, "a", ask)
	}
	now := d.now().Add(time.Hour)
	d.now = func() time.Time { return now }
	got := execute(t, d, m, "a", ask)
	if len(got.Reports[0].Questions) != 4 {
		t.Fatal("historical report follow-up blocked")
	}
	_, err := d.db.ExecContext(t.Context(), "UPDATE couples SET status='archived'")
	must(t, err)
	var count int
	must(t, d.db.QueryRowContext(t.Context(), "SELECT count(*) FROM ai_requests").Scan(&count))
	if count != 0 {
		t.Fatal("archive retained recovery data")
	}
}
