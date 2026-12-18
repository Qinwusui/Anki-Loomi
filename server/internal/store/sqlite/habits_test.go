package sqlite

import (
	"bytes"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestHabitPoolRace migrates an existing sealed chore, then races contributions against its reversal.
func TestHabitPoolRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	id := uuid.NewString()
	chore := func(uid, action string, rev int64) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			book, _, e := g.Chores.Chores(ctx, nil)
			if e != nil {
				return e
			}
			day := ""
			if len(book.Items) > 0 {
				day = book.Items[0].Start
			}
			_, _, e = g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: action, Revision: rev, Zone: "UTC", Interval: 1, Points: 8, Title: "清扫", Date: day})
			return e
		})
	}
	must(t, chore("a", "Invite", 0))
	must(t, chore("b", "Accept", 1))
	must(t, chore("a", "Done", 2))
	_, e := d.db.ExecContext(ctx, "DROP TRIGGER clear_habits; DROP TABLE habits; PRAGMA user_version=24")
	must(t, e)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, d.Backup(ctx, path))
	d, e = Open(ctx, path, config.Config{Master: d.key})
	must(t, e)
	defer func() { must(t, d.Close()) }()
	read := func(uid string) store.HabitBook {
		var v store.HabitBook
		must(t, d.Within(ctx, uid, false, func(g store.Group) error {
			var err error
			v, _, err = g.Habits.Habits(ctx, nil)
			return err
		}))
		return v
	}
	give := func(uid, key string, points, rev int64) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			_, _, err := g.Habits.Habits(ctx, &store.HabitChange{ID: key, Couple: g.Pair.ID, Action: "Give", Revision: rev, Amount: points})
			return err
		})
	}
	if read("a").Available != 8 || read("b").Available != 0 {
		t.Fatal("bad migration")
	}
	if give("b", id, 1, 0) == nil || give("a", id, 0, 0) == nil || give("a", id, -1, 0) == nil {
		t.Fatal("overdraft")
	}
	must(t, chore("a", "Undo", 3))
	if give("a", id, 1, 0) == nil {
		t.Fatal("reversed income")
	}
	must(t, chore("a", "Done", 4))
	if give("a", id, 6, 0) == nil {
		t.Fatal("stale preview survived a reversal and redo")
	}
	rev := read("a").Revision
	var wg sync.WaitGroup
	var errs [8]error
	for i := range errs {
		wg.Go(func() { errs[i] = give("a", id, 6, rev) })
	}
	wg.Wait()
	ok := 0
	for _, err := range errs {
		if err == nil {
			ok++
		} else if !errors.Is(err, store.Conflict) {
			t.Fatal(err)
		}
	}
	if ok != 1 || give("a", id, 1, rev+1) == nil || give("a", uuid.NewString(), 3, rev+1) == nil {
		t.Fatal("double debit")
	}
	if !errors.Is(chore("a", "Undo", 5), store.Conflict) {
		t.Fatal("spent income reversed")
	}
	a, b := read("a"), read("b")
	if a.Available != 2 || b.Available != 0 || b.Pool != 6 || len(a.Gifts) != 1 || a.Gifts[0].Actor != "a" || read("c").Pool != 0 {
		t.Fatal("wrong balances")
	}
	_, e = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", a.Couple)
	must(t, e)
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM habits").Scan(&n))
	if n != 0 {
		t.Fatal("leak")
	}
}

// TestHabitWeek covers civil days across New Year, pauses, makeup, and immutable personal awards.
func TestHabitWeek(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	clock := time.Date(2026, 12, 30, 16, 0, 0, 0, time.UTC)
	d.now = func() time.Time { return clock }
	id := uuid.NewString()
	rule := store.HabitRule{Title: "private habit", Reward: "远足", Zone: "Asia/Shanghai", Weekly: 2, Points: 5}
	var rev int64
	send := func(uid, action, date string, want error) store.HabitBook {
		var v store.HabitBook
		err := d.Within(ctx, uid, true, func(g store.Group) error {
			var e error
			v, _, e = g.Habits.Habits(ctx, &store.HabitChange{ID: id, Couple: g.Pair.ID, Action: action, Revision: rev, Rule: rule, Date: date})
			return e
		})
		if !errors.Is(err, want) {
			t.Fatalf("%s %s: %v", uid, action, err)
		}
		if err == nil {
			rev = v.Revision
		}
		return v
	}
	rule.Weekdays = []int{1}
	send("a", "Invite", "", store.Bad)
	rule.Weekdays = nil
	send("a", "Invite", "", nil)
	send("b", "Join", "", nil)
	send("a", "Mark", "2026-12-30", store.Bad)
	send("a", "Mark", "2027-01-01", store.Bad)
	clock = clock.Add(24 * time.Hour)
	send("a", "Pause", "", nil)
	send("b", "Mark", "2027-01-01", nil)
	clock = clock.Add(72 * time.Hour)
	send("a", "Resume", "", nil)
	send("a", "Mark", "2027-01-01", store.Bad)
	send("a", "Mark", "2026-12-31", nil)
	if send("a", "Mark", "2027-01-04", nil).Available != 0 {
		t.Fatal("week rolled")
	}
	if send("b", "Mark", "2026-12-31", nil).Available != 5 || send("b", "Mark", "2027-01-03", nil).Available != 5 {
		t.Fatal("award count")
	}
	var payload []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM habits").Scan(&payload))
	if bytes.Contains(payload, []byte("private habit")) {
		t.Fatal("plaintext")
	}
	id, rev = uuid.NewString(), 0
	rule.Weekly, rule.Dates = 0, []string{"2027-01-04"}
	send("a", "Invite", "", nil)
	send("b", "Join", "", nil)
	send("a", "Mark", "2027-01-03", store.Bad)
	if send("a", "Mark", "2027-01-04", nil).Available != 5 {
		t.Fatal("fixed date")
	}
}

// TestHabitGiveAgainstUndo verifies that an older client reversing a chore cannot double-spend it.
func TestHabitGiveAgainstUndo(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	id, gift := uuid.NewString(), uuid.NewString()
	clock := time.Date(2026, 12, 18, 1, 0, 0, 0, time.UTC)
	d.now = func() time.Time { return clock }
	submit := func(uid, action string, rev int64) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			if action == "Give" {
				_, _, err := g.Habits.Habits(ctx, &store.HabitChange{ID: gift, Couple: g.Pair.ID, Action: action, Revision: rev, Amount: 3})
				return err
			}
			_, _, err := g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: action, Revision: rev, Title: "洗衣", Zone: "UTC", Interval: 1, Points: 3, Date: "2026-12-18"})
			return err
		})
	}
	must(t, submit("a", "Invite", 0))
	must(t, submit("b", "Accept", 1))
	must(t, submit("a", "Done", 2))
	var wg sync.WaitGroup
	var undo, give error
	wg.Go(func() { undo = submit("a", "Undo", 3) })
	wg.Go(func() { give = submit("a", "Give", 1) })
	wg.Wait()
	if (give == nil) == (undo == nil) || !errors.Is(errors.Join(undo, give), store.Conflict) {
		t.Fatal(undo, give)
	}
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		book, _, err := g.Habits.Habits(ctx, nil)
		if err == nil && (book.Available != 0 || book.ChorePoints != book.Pool) {
			t.Fatal("unbalanced pool")
		}
		return err
	}))
}
