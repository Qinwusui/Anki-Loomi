package sqlite

import (
	"bytes"
	"com.anki.loomi/server/internal/config"
	"errors"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestTodoRace checks stale edits, sealed storage and pair isolation.
func TestTodoRace(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	id := uuid.NewString()
	save := func(user string, rev int64, title string) error {
		return d.Within(ctx, user, true, func(g store.Group) error {
			_, _, err := g.Todos.Todos(ctx, &store.TodoChange{ID: id, Couple: g.Pair.ID, Revision: rev, Action: "Save", Task: &store.Todo{Title: title}})
			return err
		})
	}
	must(t, save("a", 0, "sensitive task"))
	var payload []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM todos WHERE id=?", id).Scan(&payload))
	if bytes.Contains(payload, []byte("sensitive task")) {
		t.Fatal("plaintext task")
	}
	var wg sync.WaitGroup
	var errs [2]error
	for i, user := range []string{"a", "b"} {
		wg.Go(func() { errs[i] = save(user, 1, user) })
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	must(t, d.Within(ctx, "c", false, func(g store.Group) error {
		book, _, err := g.Todos.Todos(ctx, nil)
		if len(book.Items) != 0 {
			t.Fatal("cross pair read")
		}
		return err
	}))
}

// TestTodoMigrationFrom21 preserves a paired user's calendar when upgrading.
func TestTodoMigrationFrom21(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		_, _, err := g.Calendar.Calendar(ctx, &store.CalendarChange{ID: uuid.NewString(), Couple: g.Pair.ID, Action: "Save", Plan: &store.Plan{Title: "calendar", Date: "2027-01-04", Start: "09:00", End: "10:00", Zone: "UTC"}})
		return err
	}))
	_, err := d.db.ExecContext(ctx, "DROP TABLE todos; PRAGMA user_version=21")
	must(t, err)
	file := filepath.Join(t.TempDir(), "v21.db")
	must(t, d.Backup(ctx, file))
	opened, err := Open(ctx, file, config.Config{Master: d.key})
	must(t, err)
	defer func() { must(t, opened.Close()) }()
	must(t, opened.Within(ctx, "a", false, func(g store.Group) error {
		book, _, err := g.Calendar.Calendar(ctx, nil)
		if err != nil {
			return err
		}
		if len(book.Items) != 1 || book.Items[0].Plan.Title != "calendar" {
			t.Fatal("lost existing plan")
		}
		_, _, err = g.Todos.Todos(ctx, nil)
		return err
	}))
}
