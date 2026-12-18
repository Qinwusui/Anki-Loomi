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

// TestCheckoutRace simulates two tabs confirming the same cart, including a stale replay.
func TestCheckoutRace(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	product := store.Product{List: "groceries", Unit: "kg", Quantity: "0.1"}
	ref := store.CartItem{ID: uuid.NewString(), Revision: 2}
	order := store.Checkout{Order: uuid.NewString(), Items: []store.CartItem{ref}, Seconds: 1800000000, Total: 11, Parts: []store.ExpensePart{{Amount: 11, Category: "x"}}}
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		rows, e := g.Finance.Accounts(ctx, &store.Account{Name: "wallet", PoolType: "shared"})
		if e != nil {
			return e
		}
		order.Account = rows[0]["id"].(string)
		_, _, e = g.Todos.Todos(ctx, &store.TodoChange{ID: ref.ID, Couple: g.Pair.ID, Action: "Save", Task: &store.Todo{Title: "x", Shopping: &product}})
		if e != nil {
			return e
		}
		_, _, e = g.Todos.Todos(ctx, &store.TodoChange{ID: ref.ID, Couple: g.Pair.ID, Action: "Claim", Revision: 1})
		return e
	}))
	// A failure after the first split must leave both the cart and balance unchanged.
	_, err := d.db.ExecContext(ctx, `CREATE TRIGGER interrupt_split BEFORE INSERT ON finance_transactions
        WHEN NEW.category='reject' BEGIN SELECT RAISE(ABORT,'stop'); END`)
	must(t, err)
	broken := order
	broken.Parts = []store.ExpensePart{{Amount: 10, Category: "first"}, {Amount: 1, Category: "reject"}}
	err = d.Within(ctx, "a", true, func(g store.Group) error {
		_, _, e := g.Todos.Todos(ctx, &store.TodoChange{Couple: g.Pair.ID, Action: "Checkout", Checkout: &broken})
		return e
	})
	if err == nil {
		t.Fatal("expected failure on second split")
	}
	var balance int64
	must(t, d.db.QueryRowContext(ctx, "SELECT balance_cents FROM finance_accounts WHERE id=?", order.Account).Scan(&balance))
	if balance != 0 {
		t.Fatal("partial split committed")
	}

	var wg sync.WaitGroup
	var results [2]error
	for i := range results {
		wg.Go(func() {
			results[i] = d.Within(ctx, "a", true, func(g store.Group) error {
				_, _, err := g.Todos.Todos(ctx, &store.TodoChange{Couple: g.Pair.ID, Action: "Checkout", Checkout: &order})
				return err
			})
		})
	}
	wg.Wait()
	if (results[0] == nil) == (results[1] == nil) || !errors.Is(errors.Join(results[:]...), store.Conflict) {
		t.Fatal(results)
	}
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		rows, e := g.Finance.Transactions(ctx, nil)
		if e == nil && len(rows) != 1 {
			t.Fatal("duplicate charge")
		}
		return e
	}))
}

// TestShoppingMigrationFrom22 opens a real pre-receipt database and keeps its existing todos.
func TestShoppingMigrationFrom22(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	id := uuid.NewString()
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		_, _, e := g.Todos.Todos(ctx, &store.TodoChange{ID: id, Couple: g.Pair.ID, Action: "Save", Task: &store.Todo{Title: "old"}})
		return e
	}))
	_, err := d.db.ExecContext(ctx, "DROP TRIGGER clear_shopping_orders; DROP TABLE shopping_receipts; DROP TABLE shopping_orders; PRAGMA user_version=22")
	must(t, err)
	file := filepath.Join(t.TempDir(), "v22.db")
	must(t, d.Backup(ctx, file))
	opened, err := Open(ctx, file, config.Config{Master: d.key})
	must(t, err)
	defer func() { must(t, opened.Close()) }()
	must(t, opened.Within(ctx, "a", true, func(g store.Group) error {
		book, _, e := g.Todos.Todos(ctx, nil)
		if e != nil {
			return e
		}
		if len(book.Items) != 1 || book.Items[0].ID != id || !book.Recoverable {
			t.Fatal("existing task lost")
		}
		_, _, e = g.Todos.Todos(ctx, &store.TodoChange{Couple: g.Pair.ID, Action: "ResolveCheckout", ID: uuid.NewString()})
		return e
	}))
}
