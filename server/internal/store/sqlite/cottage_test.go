package sqlite

import (
	"bytes"
	"errors"
	"fmt"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestCottageMigrationRace opens a genuine v35 sealed ledger with personal coupon debits.
func TestCottageMigrationRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	pair, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	raw := fmt.Sprintf(`{"couple":%q,"revision":8,"items":[{"id":"old","marks":[{"actor":"a","delta":16}]}],"gifts":[{"id":"gift","actor":"a","amount":7}],"coupons":{"tickets":[{"id":"old","buyer":"a","cost":4,"state":"Ready"}]}}`, pair.ID)
	payload, e := crypto.Seal(d.key, "habits:"+pair.ID+":8", []byte(raw))
	must(t, e)
	_, e = d.db.ExecContext(ctx, "INSERT INTO habits(couple,revision,payload) VALUES(?,8,?)", pair.ID, payload)
	must(t, e)
	_, e = d.db.ExecContext(ctx, "PRAGMA user_version=35")
	must(t, e)
	path := filepath.Join(t.TempDir(), "v35.db")
	must(t, d.Backup(ctx, path))
	restored, e := Open(ctx, path, config.Config{Master: d.key})
	must(t, e)
	defer func() { must(t, restored.Close()) }()
	var v int
	must(t, restored.db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&v))
	if v != 38 {
		t.Fatal("legacy writers could discard purchases")
	}
	date := time.Date(2026, 12, 18, 16, 0, 0, 0, time.UTC)
	restored.now = func() time.Time { return date }
	change := func(uid string, in *store.HabitChange) (store.HabitBook, error) {
		var book store.HabitBook
		err := restored.Within(ctx, uid, in != nil, func(g store.Group) error {
			var inner error
			book, _, inner = g.Habits.Habits(ctx, in)
			return inner
		})
		return book, err
	}
	read := func(uid string) store.HabitBook {
		b, err := change(uid, nil)
		must(t, err)
		return b
	}
	before := read("a")
	if before.Available != 5 || before.Pool != 7 || before.Cottage.Today != "2026-12-19" {
		t.Fatal("wrong migration")
	}
	buy := store.HabitChange{ID: uuid.NewString(), Couple: pair.ID, Action: "Cottage", Revision: 8, Cottage: &store.CottageOrder{Kind: store.CottageBuy, Item: "Lantern", Price: 3, Pool: 7}}
	if _, err := change("c", &buy); !errors.Is(err, store.Conflict) {
		t.Fatal("crossed pairs", err)
	}
	// Even a failure after the sealed write must roll back ownership and debit together.
	abort := errors.New("abort after write")
	e = restored.Within(ctx, "b", true, func(g store.Group) error {
		result, _, err := g.Habits.Habits(ctx, &buy)
		if err != nil {
			return err
		}
		if result.Pool != 4 || len(result.Cottage.Purchases) != 1 {
			return errors.New("missing delivery")
		}
		return abort
	})
	if !errors.Is(e, abort) {
		t.Fatal(e)
	}
	if rolledBack := read("a"); rolledBack.Pool != 7 || rolledBack.Revision != 8 || len(rolledBack.Cottage.Purchases) != 0 {
		t.Fatal("partial commit")
	}
	var wg sync.WaitGroup
	outcomes := make([]error, 8)
	for i := range outcomes {
		wg.Go(func() {
			cmd := buy
			if i%2 == 0 {
				cmd.ID = uuid.NewString()
			}
			_, outcomes[i] = change([]string{"a", "b"}[i%2], &cmd)
		})
	}
	wg.Wait()
	successes := 0
	for _, err := range outcomes {
		if err == nil {
			successes++
		} else if !errors.Is(err, store.Conflict) {
			t.Fatal(err)
		}
	}
	if successes != 1 {
		t.Fatal("non-atomic purchase", successes)
	}
	// A v35 client contribution rewrites the book. It must retain ownership and signed costs.
	_, e = change("a", &store.HabitChange{ID: uuid.NewString(), Couple: pair.ID, Action: "Give", Revision: 9, Amount: 1})
	must(t, e)
	for i, day := range []string{"2026-12-19", "2027-12-19"} {
		_, e = change("b", &store.HabitChange{ID: uuid.NewString(), Couple: pair.ID, Action: "Cottage", Revision: int64(10 + i), Cottage: &store.CottageOrder{Kind: store.CottageWater, Day: day}})
		must(t, e)
		date = date.AddDate(1, 0, 0)
	}
	after := read("a")
	if after.Available != 4 || read("b").Available != 0 || after.Pool != 5 || len(after.Cottage.Purchases) != 1 || len(after.Cottage.Care) != 1 || after.Cottage.Care[0].Count != 2 || len(after.Coupons.Tickets) != 1 {
		t.Fatal("incorrect projection")
	}
	must(t, restored.db.QueryRowContext(ctx, "SELECT payload FROM habits WHERE couple=?", pair.ID).Scan(&payload))
	if bytes.Contains(payload, []byte("Lantern")) {
		t.Fatal("plaintext")
	}
}
