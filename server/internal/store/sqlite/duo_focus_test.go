package sqlite

import (
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestDuoFocusRace exercises upgrade, expiry, racing old clients and recovery after reopening.
func TestDuoFocusRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER IF EXISTS pause_duo; DROP TRIGGER IF EXISTS clear_duo; DROP TABLE IF EXISTS focus_invites; DROP TABLE IF EXISTS focus_members; PRAGMA user_version=30")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	now := time.Unix(1800000000, 0)
	clock := func() time.Time { return now }
	d.now = clock
	apply := func(user, action, key string) (r store.DuoState, e error) {
		e = d.Within(ctx, user, action != "Read", func(g store.Group) error {
			var err error
			r, err = g.Duo.Focus(ctx, store.DuoRequest{Couple: g.Pair.ID, Action: store.DuoAction(action), Key: key, Minutes: 15, Title: "读书"})
			return err
		})
		return
	}
	act := func(user, action, key string) store.DuoState { v, e := apply(user, action, key); must(t, e); return v }
	read := func(user string) store.DuoState { return act(user, "Read", "") }
	invite := func() string { return act("a", "Invite", read("a").Key).Key }
	act("b", "Start", read("b").Key)
	now = now.Add(901 * time.Second)
	if read("b").Finished != nil {
		t.Fatal("personal timer cannot grant a duo reward")
	}
	expired := invite()
	now = now.Add(6 * time.Minute)
	if _, e := apply("b", "Accept", expired); e == nil || read("b").Invite != nil {
		t.Fatal("expired invitation")
	}
	key := invite()
	var wg sync.WaitGroup
	var left, right error
	wg.Go(func() { _, left = apply("b", "Accept", key) })
	wg.Go(func() {
		right = d.Within(ctx, "a", true, func(g store.Group) error {
			_, e := g.Social.Entries(ctx, "focus/start", &store.Entry{Title: "我的", EndsAt: now.Unix() + 60})
			return e
		})
	})
	wg.Wait()
	if (left == nil) == (right == nil) || !errors.Is(errors.Join(left, right), store.Conflict) {
		t.Fatalf("mutual exclusion %v %v", left, right)
	}
	if right == nil {
		now = now.Add(61 * time.Second)
		if _, e := apply("b", "Accept", key); e == nil {
			t.Fatal("queued after personal focus")
		}
		act("b", "Accept", invite())
	}
	a, b := read("a"), read("b")
	if a.Mine == b.Mine || a.Mode != "Together" || len(a.Active) != 2 || a.Active[0].EndsAt != now.Unix()+900 || a.Active[1].EndsAt != now.Unix()+900 {
		t.Fatal("clock mismatch")
	}
	act("a", "Stop", a.Mine)
	must(t, d.Close())
	d, err = Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	d.now = clock
	now = now.Add(5 * time.Minute)
	if read("b").Mode != "Choice" {
		t.Fatal("lost exit")
	}
	if r := act("b", "Continue", b.Mine); r.Mode != "Solo" || r.Active[0].EndsAt != now.Unix()+600 {
		t.Fatal("reset timer")
	}
	now = now.Add(601 * time.Second)
	if read("a").Finished != nil || read("b").Finished == nil {
		t.Fatal("early leaver credited or peer lost")
	}
	newer := act("b", "Accept", invite())
	for _, op := range []string{"Continue", "Stop"} {
		if _, e := apply("b", op, b.Mine); e == nil {
			t.Fatal("stale action")
		}
	}
	if read("b").Mine != newer.Mine {
		t.Fatal("late stop")
	}
	act("a", "Stop", read("a").Mine)
	now = now.Add(901 * time.Second)
	if _, e := apply("b", "Continue", newer.Mine); e == nil || read("b").Finished.ID != b.Mine {
		t.Fatal("restarted after deadline or credited without consent")
	}
}

// TestDuoFocusCredit checks server date, actor-bound receipts, manual backfill and multiple devices.
func TestDuoFocusCredit(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	now := time.Date(2026, 12, 19, 15, 50, 0, 0, time.UTC)
	d.now = func() time.Time { return now }
	habit := uuid.NewString()
	changeHabit := func(user, action string, revision int64, date string) (book store.HabitBook, e error) {
		e = d.Within(ctx, user, action != "", func(g store.Group) error {
			var cmd *store.HabitChange
			if action != "" {
				cmd = &store.HabitChange{Couple: g.Pair.ID, ID: habit, Revision: revision, Action: action, Date: date, Rule: store.HabitRule{Title: "读书", Points: 3, Weekly: 1, Zone: "Asia/Taipei"}}
			}
			var err error
			book, _, err = g.Habits.Habits(ctx, cmd)
			return err
		})
		return
	}
	_, e := changeHabit("a", "Invite", 0, "")
	must(t, e)
	_, e = changeHabit("b", "Join", 1, "")
	must(t, e)
	apply := func(user, action, key, target string, rev int64) (r store.DuoState, e error) {
		e = d.Within(ctx, user, true, func(g store.Group) error {
			var err error
			r, err = g.Duo.Focus(ctx, store.DuoRequest{Couple: g.Pair.ID, Action: store.DuoAction(action), Key: key, Minutes: 15, Title: "阅读", Target: target, Revision: rev})
			return err
		})
		return
	}
	pending, e := apply("a", "Invite", "", "", 0)
	must(t, e)
	b, e := apply("b", "Accept", pending.Key, "", 0)
	must(t, e)
	a, e := apply("a", "Read", "", "", 0)
	must(t, e)
	if _, err := apply("a", "Mark", a.Mine, habit, 2); err == nil {
		t.Fatal("early mark")
	}
	now = now.Add(25 * time.Hour)
	if _, err := apply("a", "Mark", b.Mine, habit, 2); err == nil {
		t.Fatal("another actor")
	}
	var wg sync.WaitGroup
	var errs [8]error
	for i := range errs {
		wg.Go(func() { _, errs[i] = apply("a", "Mark", a.Mine, habit, 2) })
	}
	wg.Wait()
	success := 0
	for _, err := range errs {
		if err == nil {
			success++
		} else if !errors.Is(err, store.Conflict) {
			t.Fatal(err)
		}
	}
	if success != 1 {
		t.Fatal("replay")
	}
	book, e := changeHabit("a", "", 0, "")
	must(t, e)
	if book.Available != 3 || len(book.Items[0].Marks) != 1 || book.Items[0].Marks[0].Date != "2026-12-20" {
		t.Fatal("wrong date or credit")
	}
	if _, err := changeHabit("a", "Mark", 3, "2026-12-20"); err == nil {
		t.Fatal("manual replay")
	}
	_, e = changeHabit("b", "Mark", 3, "2026-12-20")
	must(t, e)
	if _, err := apply("b", "Mark", b.Mine, habit, 4); err == nil {
		t.Fatal("double mark")
	}
	opaque := uuid.NewString()
	for range 2 {
		_, e = apply("b", "Local", b.Mine, opaque, 0)
		must(t, e)
	}
	if _, err := apply("b", "Local", b.Mine, uuid.NewString(), 0); err == nil {
		t.Fatal("changed private target")
	}
	if _, err := apply("a", "Local", a.Mine, opaque, 0); err == nil {
		t.Fatal("shared then private")
	}
}

// TestDuoFocusSeal keeps reasons encrypted at rest but readable by paired legacy clients.
func TestDuoFocusSeal(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		rows, e := g.Social.Entries(ctx, "focus/start", &store.Entry{Title: "隐藏事由", EndsAt: time.Now().Unix() + 300})
		if e == nil && (len(rows) != 1 || rows[0]["title"] != "隐藏事由") {
			t.Fatal("legacy response lost")
		}
		return e
	}))
	var exposed int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM focus_sessions WHERE title='隐藏事由'").Scan(&exposed))
	if exposed != 0 {
		t.Fatal("plaintext title persisted")
	}
}
