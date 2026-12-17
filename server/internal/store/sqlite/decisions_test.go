package sqlite

import (
	"com.anki.loomi/server/internal/decision"
	"com.anki.loomi/server/internal/store"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

func TestDecisions(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	_, e := d.db.ExecContext(ctx, "UPDATE users SET gender='female'")
	must(t, e)
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	cid := p.ID
	run := func(uid string, q decision.Request) decision.View {
		t.Helper()
		_, _, err := d.ChangeDecision(ctx, uid, q, nil)
		must(t, err)
		result, err := d.Decisions(ctx, uid, cid)
		must(t, err)
		return *result.Current
	}
	r := run("a", decision.Request{Action: "create", Couple: cid, Title: "晚餐", Options: []string{"鱼", "面", "粥"}})
	if r.Invite == "" {
		t.Fatal("missing chat card")
	}
	if _, err := d.Decisions(ctx, "c", cid); !errors.Is(err, store.Forbidden) {
		t.Fatal("other pair")
	}
	cmd := func(action string) decision.Request {
		return decision.Request{ID: r.ID, Couple: cid, Version: r.Version, Action: action, Index: r.Choice}
	}
	a := cmd("submit")
	a.Vote = decision.Vote{Ratings: []int{3, 2, 1}, Note: "private-note", Consent: true}
	r = run("a", a)
	other, e := d.Decisions(ctx, "b", cid)
	must(t, e)
	raw, e := json.Marshal(other)
	must(t, e)
	if !other.Current.OtherSubmitted || other.Current.Mine != nil || strings.Contains(string(raw), "private-note") {
		t.Fatal("leak")
	}
	var blob []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM decisions").Scan(&blob))
	if strings.Contains(string(blob), "private-note") {
		t.Fatal("plain text")
	}
	b := cmd("submit")
	b.Vote = decision.Vote{Ratings: []int{0, 3, 1}}
	r = run("b", b)
	if r.Choice != 1 || len(r.Ranking) != 2 || r.Ranking[0].Score != 84 {
		t.Fatal("ranking")
	}
	r = run("a", cmd("confirm"))
	stale := cmd("confirm")
	change := cmd("choose")
	change.Index = 2
	r = run("b", change)
	if r.PartnerConfirmed {
		t.Fatal("old confirmation remained")
	}
	if _, _, err := d.ChangeDecision(ctx, "b", stale, nil); !errors.Is(err, store.Conflict) {
		t.Fatal("stale")
	}
	r = run("b", cmd("confirm"))
	r = run("a", cmd("confirm"))
	if !r.Done || r.Mine != nil || r.Choice != 2 {
		t.Fatal("agreement")
	}
	if !r.Shared {
		t.Fatal("result was not automatically shared")
	}
	if _, _, err := d.ChangeDecision(ctx, "a", cmd("share"), nil); !errors.Is(err, store.Conflict) {
		t.Fatal("duplicate")
	}
	if _, e = d.Pair(ctx, "a", "unbind", ""); e != nil {
		t.Fatal(e)
	}
	if _, e = d.Decisions(ctx, "a", cid); !errors.Is(e, store.Forbidden) {
		t.Fatal("cooling")
	}
}
