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

// TestChoreRace checks local Sunday to Monday, expiry, replay, isolation and the encrypted credit.
func TestChoreRace(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	clock := time.Date(2026, 12, 27, 15, 59, 0, 0, time.UTC)
	d.now = func() time.Time { return clock }
	id := uuid.NewString()
	change := func(actor, action, date string, rev int64) error {
		return d.Within(ctx, actor, true, func(g store.Group) error {
			_, _, e := g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: action, Title: "private housework", Zone: "Asia/Shanghai", Interval: 1, Points: 8, Revision: rev, Date: date})
			return e
		})
	}
	must(t, change("a", "Invite", "", 0))
	must(t, change("b", "Accept", "", 1))
	if e := change("b", "Done", "2026-12-28", 2); !errors.Is(e, store.Bad) {
		t.Fatal(e)
	}
	must(t, change("a", "Swap", "2026-12-27", 2))
	clock = clock.Add(time.Minute)
	if e := change("b", "Accept", "", 3); !errors.Is(e, store.Conflict) {
		t.Fatal(e)
	}
	must(t, change("a", "Skip", "2026-12-27", 3))
	var wg sync.WaitGroup
	var errs [8]error
	for i := range errs {
		wg.Go(func() { errs[i] = change("a", "Done", "2026-12-27", 4) })
	}
	wg.Wait()
	ok := 0
	for _, e := range errs {
		if e == nil {
			ok++
		} else if !errors.Is(e, store.Conflict) {
			t.Fatal(e)
		}
	}
	if ok != 1 {
		t.Fatal("duplicate completion", ok)
	}
	must(t, change("b", "Done", "2026-12-28", 5))
	must(t, change("a", "Undo", "2026-12-27", 6))
	if e := change("a", "Done", "2026-12-27", 4); !errors.Is(e, store.Conflict) {
		t.Fatal(e)
	}
	var payload []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM chores WHERE id=?", id).Scan(&payload))
	if bytes.Contains(payload, []byte("private housework")) {
		t.Fatal("plaintext chore")
	}
	for _, actor := range []string{"a", "b", "c"} {
		must(t, d.Within(ctx, actor, false, func(g store.Group) error {
			book, _, e := g.Chores.Chores(ctx, nil)
			if e != nil {
				return e
			}
			if actor == "c" {
				if len(book.Items) != 0 {
					t.Fatal("cross pair")
				}
				return nil
			}
			sums := map[string]int{}
			for _, entry := range book.Items[0].Entries {
				sums[entry.Actor] += entry.Delta
			}
			if sums["a"] != 0 || sums["b"] != 8 {
				t.Fatal("wrong personal totals")
			}
			return nil
		}))
	}
	_, err := d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=(SELECT couple FROM chores LIMIT 1)")
	must(t, err)
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM chores").Scan(&count))
	if count != 0 {
		t.Fatal("archive leaked chores")
	}
}

// TestChoreMigrationFrom23 opens an existing encrypted todo alongside a fresh chore store.
func TestChoreMigrationFrom23(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	id := uuid.NewString()
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		_, _, e := g.Todos.Todos(ctx, &store.TodoChange{ID: id, Couple: g.Pair.ID, Action: "Save", Task: &store.Todo{Title: "old"}})
		return e
	}))
	_, err := d.db.ExecContext(ctx, "DROP TRIGGER clear_chores; DROP TABLE chores; PRAGMA user_version=23")
	must(t, err)
	file := filepath.Join(t.TempDir(), "v23.db")
	must(t, d.Backup(ctx, file))
	opened, err := Open(ctx, file, config.Config{Master: d.key})
	must(t, err)
	defer func() { must(t, opened.Close()) }()
	must(t, opened.Within(ctx, "a", true, func(g store.Group) error {
		book, _, e := g.Todos.Todos(ctx, nil)
		if e != nil {
			return e
		}
		if len(book.Items) != 1 || book.Items[0].ID != id {
			t.Fatal("old todo missing")
		}
		_, _, e = g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: "Invite", Title: "new", Zone: "UTC", Interval: 7})
		return e
	}))
}

// TestChoreRollback verifies that a future same-transaction debit check can veto an undo.
// Rejected writes must leave both the balance and the visible completion untouched.
func TestChoreRollback(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	id := uuid.NewString()
	change := func(actor, action, date string, rev int64, reject bool) error {
		return d.Within(ctx, actor, true, func(g store.Group) error {
			book, _, e := g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: action, Title: "weekly", Zone: "UTC", Interval: 7, Points: 6, Revision: rev, Date: date})
			if e != nil {
				return e
			}
			if reject && book.Earned(actor) < 6 {
				return store.Conflict
			}
			return nil
		})
	}
	must(t, change("a", "Invite", "", 0, false))
	must(t, change("b", "Accept", "", 1, false))
	day := d.now().UTC().Format(time.DateOnly)
	must(t, change("a", "Done", day, 2, true))
	if e := change("a", "Undo", day, 3, true); !errors.Is(e, store.Conflict) {
		t.Fatal("overdraft accepted")
	}
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		book, _, e := g.Chores.Chores(ctx, nil)
		if e != nil {
			return e
		}
		if book.Earned("a") != 6 || book.Earned("b") != 0 || book.Items[0].Revision != 3 || len(book.Items[0].Entries) != 1 {
			t.Fatal("balance or revision changed")
		}
		return nil
	}))
}
