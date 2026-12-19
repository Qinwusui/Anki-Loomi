package sqlite

import (
	"database/sql"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
)

// TestMeetingTrend checks actual saved rows, replacement connections and a normal online backup.
func TestMeetingTrend(t *testing.T) {
	ctx, d := t.Context(), fixture(t)
	now := time.Unix(1800000000, 0)
	d.now = func() time.Time { return now }
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	for _, uid := range []string{"a", "b"} {
		_, _, e := d.ChangeLocationShare(ctx, uid, store.LocationShare{CoupleID: p.ID, Mode: store.LocationPrecise})
		must(t, e)
	}
	var round string
	changeMeeting := func(uid, act, version string) (r store.MeetingState, err error) {
		err = d.Within(ctx, uid, act != "", func(g store.Group) error {
			var e error
			r, e = g.Location.Meeting(ctx, store.MeetingRequest{UserID: uid, CoupleID: p.ID, Action: act, Version: version, Round: round})
			return e
		})
		return
	}
	read := func(uid string) store.MeetingState {
		t.Helper()
		r, e := changeMeeting(uid, "", "")
		must(t, e)
		return r
	}
	aRevision := int64(1)
	skew := int64(0)
	save := func(uid string, lat, accuracy float64) {
		revision := int64(1)
		if uid == "a" {
			revision = aRevision
		}
		t.Helper()
		lon := 0.0
		must(t, d.Within(ctx, uid, true, func(g store.Group) error {
			_, e := g.Location.SaveFix(ctx, store.LocationFix{CoupleID: p.ID, Revision: revision, SampledAt: now.Unix() + skew, Latitude: &lat, Longitude: &lon, Accuracy: accuracy}, "")
			return e
		}))
	}
	count := func(want int) {
		t.Helper()
		var got int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM trend.samples").Scan(&got))
		if got != want {
			t.Fatalf("stored %d samples, want %d", got, want)
		}
	}
	a, e := changeMeeting("a", "enable", read("a").Version)
	must(t, e)
	save("a", 0, 10)
	// Received before mutual consent, even though the partner device clock leads by 11s.
	skew = 11
	save("b", 0.01, 10)
	skew = 0
	count(0)
	if !a.TrendMine || a.Trend {
		t.Fatal("single consent enabled")
	}
	now = now.Add(time.Second)
	b, e := changeMeeting("b", "enable", a.Version)
	must(t, e)
	if !b.Trend {
		t.Fatal("both consented")
	}
	now = now.Add(11 * time.Second)
	save("a", 0, 10)
	count(0)
	now = now.Add(120 * time.Second)
	save("b", 0.01, 10)
	count(0)
	save("a", 0, 0)
	count(0)
	now = now.Add(time.Second)
	save("a", 0, 10)
	first := now
	now = now.Add(time.Second)
	save("a", 0.002, 10)
	count(1)
	d.db.SetMaxIdleConns(0)
	for _, uid := range []string{"a", "b"} {
		got := read(uid).Samples
		if len(got) != 1 || got[0].Meters != 1100 || got[0].At != first.Unix() {
			t.Fatal("shared coarse distance missing")
		}
	}
	d.db.SetMaxIdleConns(1)
	path := filepath.Join(t.TempDir(), "snapshot.db")
	must(t, d.Backup(ctx, path))
	raw, err := sql.Open("sqlite", path)
	must(t, err)
	defer func() { must(t, raw.Close()) }()
	var n int
	must(t, raw.QueryRowContext(ctx, "SELECT count(*) FROM sqlite_master WHERE name='samples'").Scan(&n))
	if n != 0 {
		t.Fatal("trend in backup")
	}
	now = first.Add(7 * 24 * time.Hour)
	if len(read("a").Samples) != 0 {
		t.Fatal("returned expired history")
	}
	must(t, d.Expire(ctx))
	count(0)
	save("a", 0, 10)
	save("b", 0.01, 10)
	count(1)
	round = b.Round
	var wg sync.WaitGroup
	for _, act := range []string{"disable", "enable"} {
		wg.Go(func() {
			_, e := changeMeeting("a", act, b.Version)
			if e != nil && (act != "enable" || !errors.Is(e, store.Conflict)) {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	count(0)
	for _, uid := range []string{"a", "b"} {
		r := read(uid)
		if r.Trend || r.TrendMine || r.TrendPeer || len(r.Samples) != 0 {
			t.Fatal("consent or history survived shutdown")
		}
	}
	now = now.Add(time.Hour)
	save("a", 0, 10)
	save("b", 0.01, 10)
	if _, e := changeMeeting("b", "enable", b.Version); !errors.Is(e, store.Conflict) {
		t.Fatal("stale enable accepted")
	}
	count(0)
	restart := func() {
		t.Helper()
		one, err := changeMeeting("b", "enable", read("b").Version)
		must(t, err)
		if one.Trend || one.TrendPeer {
			t.Fatal("one user could restart history")
		}
		now = now.Add(time.Second)
		save("a", 0, 10)
		save("b", 0.01, 10)
		count(0)
		both, err := changeMeeting("a", "enable", one.Version)
		must(t, err)
		if !both.Trend || len(both.Samples) != 0 {
			t.Fatal("new consent inherited history")
		}
		now = now.Add(time.Second)
		save("a", 0, 10)
		save("b", 0.01, 10)
		count(1)
	}
	restart()
	_, _, e = d.ChangeLocationShare(ctx, "a", store.LocationShare{CoupleID: p.ID, Mode: store.LocationOff})
	must(t, e)
	if read("b").Trend {
		t.Fatal("revoked authorization")
	}
	count(0)
	_, _, e = d.ChangeLocationShare(ctx, "a", store.LocationShare{CoupleID: p.ID, Mode: store.LocationPrecise, Revision: 2})
	must(t, e)
	aRevision = 3
	restart()
	_, e = d.Pair(ctx, "a", "unbind", "")
	must(t, e)
	count(0)
	_, e = d.Pair(ctx, "a", "cancel", "")
	must(t, e)
	if read("a").Trend || read("b").TrendMine {
		t.Fatal("restarted after cancellation")
	}
}

// A restored main backup or torn cross-file commit must not expose or resume an old grant.
func TestMeetingTrendGenerationIsolation(t *testing.T) {
	ctx, d := t.Context(), fixture(t)
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	for _, uid := range []string{"a", "b"} {
		_, _, e = d.ChangeLocationShare(ctx, uid, store.LocationShare{CoupleID: p.ID, Mode: store.LocationPrecise})
		must(t, e)
	}
	read := func(uid string) store.MeetingState {
		var state store.MeetingState
		must(t, d.Within(ctx, uid, false, func(g store.Group) error {
			var err error
			state, err = g.Location.Meeting(ctx, store.MeetingRequest{})
			return err
		}))
		return state
	}
	for _, uid := range []string{"a", "b"} {
		q := store.MeetingRequest{UserID: uid, CoupleID: p.ID, Action: "enable", Version: read(uid).Version}
		must(t, d.Within(ctx, uid, true, func(g store.Group) error { _, err := g.Location.Meeting(ctx, q); return err }))
	}
	if !read("a").Trend || read("c").Trend {
		t.Fatal("wrong pair")
	}
	_, e = d.db.ExecContext(ctx, "UPDATE meetings SET generation='previous' WHERE couple=?", p.ID)
	must(t, e)
	for _, uid := range []string{"a", "b"} {
		if state := read(uid); state.Trend || state.TrendMine || state.TrendPeer || len(state.Samples) != 0 {
			t.Fatal("partial consent was visible")
		}
	}
	must(t, d.Expire(ctx))
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM trend.consents").Scan(&n))
	if n != 0 {
		t.Fatal("orphan authorization")
	}
}

// A real v31 fixture must not require app maintenance, change previous sharing or enable trends.
func TestMeetingMigration(t *testing.T) {
	ctx, d := t.Context(), fixture(t)
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	_, _, e = d.ChangeLocationShare(ctx, "a", store.LocationShare{CoupleID: p.ID, Mode: store.LocationPrecise})
	must(t, e)
	_, e = d.db.ExecContext(ctx, "DROP TRIGGER clear_meetings; DROP TABLE meetings; PRAGMA user_version=31")
	must(t, e)
	root := t.TempDir()
	path := filepath.Join(root, "upgrade.db")
	must(t, d.Backup(ctx, path))
	upgraded, e := Open(ctx, path, config.Config{Master: d.key, TrendDir: t.TempDir()})
	must(t, e)
	defer func() { must(t, upgraded.Close()) }()
	must(t, upgraded.Within(ctx, "a", false, func(g store.Group) error {
		share, err := g.Location.LocationShare(ctx)
		if err != nil {
			return err
		}
		r, err := g.Location.Meeting(ctx, store.MeetingRequest{})
		if share.Mode != store.LocationPrecise || share.Revision != 1 || r.Trend || r.Place != nil || r.TrendMine || r.TrendPeer {
			t.Fatal("upgrade changed consent")
		}
		return err
	}))
}
