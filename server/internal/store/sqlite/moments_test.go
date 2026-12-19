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
