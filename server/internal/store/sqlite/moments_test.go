package sqlite

import (
	"bytes"
	"errors"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// TestMomentUpgradeRace verifies TTL enforcement before maintenance and one ticket per cooldown.
func TestMomentUpgradeRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER IF EXISTS pause_moments; DROP TRIGGER IF EXISTS clear_moments; DROP TABLE IF EXISTS pair_moments; PRAGMA user_version=29")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	now := time.Unix(1800000000, 0)
	d.now = func() time.Time { return now }
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	request := func(user string, q store.MomentRequest) store.MomentResult {
		q.Couple = pair.ID
		var r store.MomentResult
		e := d.Within(ctx, user, true, func(g store.Group) error {
			var err error
			r, err = g.Moments.ApplyMoment(ctx, q)
			return err
		})
		if e != nil {
			t.Error(e)
		}
		return r
	}
	request("a", store.MomentRequest{Action: "share", Company: "private company", Hours: 1})
	var raw []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT body FROM pair_moments").Scan(&raw))
	if len(raw) == 0 || bytes.Contains(raw, []byte("private company")) {
		t.Fatal("unencrypted")
	}
	var wg sync.WaitGroup
	var count atomic.Int32
	var ticket string
	for range 8 {
		wg.Go(func() {
			if r := request("a", store.MomentRequest{Action: "pat"}); r.Pat == store.PatSubmitted {
				count.Add(1)
				ticket = r.Ticket
			}
		})
	}
	wg.Wait()
	if count.Load() != 1 || ticket == "" {
		t.Fatal("throttle")
	}
	now = now.Add(5 * time.Second)
	if request("b", store.MomentRequest{Action: "claim", Ticket: ticket}).Pat == store.PatAccepted {
		t.Fatal("stale pat")
	}
	now = now.Add(3595 * time.Second)
	if request("b", store.MomentRequest{Action: "get"}).Partner != nil {
		t.Fatal("stale mood")
	}
	must(t, d.Expire(ctx))
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM pair_moments WHERE body IS NOT NULL").Scan(&n))
	if n != 0 {
		t.Fatal("expired body retained")
	}
	ticket = request("a", store.MomentRequest{Action: "pat"}).Ticket
	off, on := false, true
	request("b", store.MomentRequest{Action: "receive", Enabled: &off})
	request("b", store.MomentRequest{Action: "receive", Enabled: &on})
	if ticket == "" || request("b", store.MomentRequest{Action: "claim", Ticket: ticket}).Pat == store.PatAccepted {
		t.Fatal("disabled mid flight")
	}
	_, err = d.Pair(ctx, "a", "unbind", "")
	must(t, err)
	err = d.Within(ctx, "b", false, func(g store.Group) error {
		_, e := g.Moments.ApplyMoment(ctx, store.MomentRequest{Couple: pair.ID, Action: "get"})
		return e
	})
	if !errors.Is(err, store.Forbidden) {
		t.Fatal("cooling capability still reads moments", err)
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived'  WHERE id=?", pair.ID)
	must(t, err)
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM pair_moments").Scan(&n))
	if n != 0 {
		t.Fatal("archive retained data")
	}
}

// TestMomentCorruptionDoesNotBlockOptOut exercises both perspectives and the original in-flight ticket.
func TestMomentCorruptionDoesNotBlockOptOut(t *testing.T) {
	ctx, d := t.Context(), fixture(t)
	d.now = func() time.Time { return time.Unix(1800000000, 0) }
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	request := func(user string, q store.MomentRequest) (store.MomentResult, error) {
		q.Couple = pair.ID
		var result store.MomentResult
		err := d.Within(ctx, user, q.Action != store.MomentGet, func(g store.Group) error {
			var e error
			result, e = g.Moments.ApplyMoment(ctx, q)
			return e
		})
		return result, err
	}
	get := store.MomentRequest{Action: store.MomentGet}
	for _, member := range []string{"a", "b"} {
		_, err = request(member, store.MomentRequest{Action: store.MomentShare, Mood: "valid-" + member})
		must(t, err)
	}
	broken := [][]byte{{1, 2, 3}}
	for _, raw := range []string{`{"mood":`, `{"mood":"mismatch","expires":1800000010}`, `{"mood":"  ","expires":1800014400}`} {
		body, err := crypto.Seal(d.key, "moment:"+pair.ID+":a", []byte(raw))
		must(t, err)
		broken = append(broken, body)
	}
	for _, bad := range broken {
		_, err = d.db.ExecContext(ctx, "UPDATE pair_moments SET body=? WHERE couple=? AND member='a'", bad, pair.ID)
		must(t, err)
		a, err := request("a", get)
		must(t, err)
		b, err := request("b", get)
		must(t, err)
		if !a.Receiving || !b.Receiving || a.Mine != nil || b.Partner != nil || a.Partner == nil || a.Partner.Mood != "valid-b" || b.Mine == nil || b.Mine.Mood != "valid-b" {
			t.Fatal("invalid body affected another projection or reception")
		}
	}
	_, err = d.db.ExecContext(ctx, "UPDATE pair_moments SET expires='invalid' WHERE couple=? AND member='a'", pair.ID)
	must(t, err)
	for _, user := range []string{"a", "b"} {
		sender := map[string]string{"a": "b", "b": "a"}[user]
		issued, e := request(sender, store.MomentRequest{Action: store.MomentPat})
		must(t, e)
		if issued.Ticket == "" {
			t.Fatal("no pending ticket")
		}
		off := false
		disabled, e := request(user, store.MomentRequest{Action: store.MomentReceive, Enabled: &off})
		must(t, e)
		after, e := request(user, get)
		must(t, e)
		claim, e := request(user, store.MomentRequest{Action: store.MomentClaim, Ticket: issued.Ticket})
		must(t, e)
		if disabled.Receiving || after.Receiving || claim.Pat != store.PatUnavailable {
			t.Fatal("opt-out ineffective")
		}
	}
	_, err = d.db.ExecContext(ctx, "DROP TABLE pair_moments")
	must(t, err)
	if _, err = request("a", get); err == nil {
		t.Fatal("database failure must propagate")
	}
}
