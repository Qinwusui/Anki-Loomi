package sqlite

import (
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"database/sql"
	"errors"
	"github.com/google/uuid"
	"path/filepath"
	"sync"
	"testing"
)

// A shared account cannot be sold twice even when both partners have the same preview.
func TestAssetConcurrentSales(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	var patch store.AssetChange
	buy := store.AssetEntry{ID: uuid.NewString(), Action: "Buy", Instrument: "Stock", Name: "A", Units: 1, Amount: 100, Date: "2026-01-30"}
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		rows, e := g.Finance.Accounts(ctx, &store.Account{Name: "test", PoolType: "shared"})
		if e != nil {
			return e
		}
		patch = store.AssetChange{Couple: g.Pair.ID, Account: rows[0]["id"].(string), Entries: []store.AssetEntry{buy}}
		_, _, e = g.Finance.Assets(ctx, &patch)
		return e
	}))
	patch.Revision = 1
	var wg sync.WaitGroup
	var errs [2]error
	for i, uid := range []string{"a", "b"} {
		wg.Go(func() {
			sale := buy
			sale.ID = uuid.NewString()
			sale.Action = "Sell"
			change := patch
			change.Entries = []store.AssetEntry{sale}
			errs[i] = d.Within(ctx, uid, true, func(g store.Group) error {
				_, _, e := g.Finance.Assets(ctx, &change)
				return e
			})
		})
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	must(t, d.Within(ctx, "c", false, func(g store.Group) error {
		books, _, e := g.Finance.Assets(ctx, nil)
		if len(books.Books) != 0 {
			t.Fatal("other pair visible")
		}
		return e
	}))
}

// TestAssetMigration preserves existing v16 signed balances and transfer references.
func TestAssetMigration(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "assets.db")
	old, err := sql.Open("sqlite", path)
	must(t, err)
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006, migration007, migration008, migration009, migration010, migration011, migration012, migration013, migration014, migration015, migration016} {
		_, err = old.ExecContext(ctx, migration)
		must(t, err)
	}
	_, err = old.ExecContext(ctx, `INSERT INTO users(id,email,password_hash,created_at) VALUES('a','a','',0),('b','b','',0);
 INSERT INTO couples(id,user_a_id,user_b_id,status,created_at) VALUES('ab','a','b','active',0);
 INSERT INTO finance_accounts VALUES('card','ab','a','personal','credit',-100,'CNY',0,'a'),('bank','ab',NULL,'shared','bank',100,'CNY',0,'a');
 INSERT INTO finance_transactions VALUES('tx','ab','card','bank','personal','a','transfer',100,'','',NULL,1,1)`)
	must(t, err)
	must(t, old.Close())
	d, err := Open(ctx, path, config.Config{})
	must(t, err)
	t.Cleanup(func() { must(t, d.Close()) })
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		accounts, e := g.Finance.Accounts(ctx, nil)
		if e != nil {
			return e
		}
		if len(accounts) != 2 || accounts[0]["balance_cents"] != int64(-100) {
			t.Fatal("balance changed")
		}
		rows, e := g.Finance.Transactions(ctx, nil)
		if e != nil {
			return e
		}
		if len(rows) != 1 || rows[0]["to_account_id"] != "bank" {
			t.Fatal("transfer changed")
		}
		_, _, e = g.Finance.Assets(ctx, &store.AssetChange{Couple: "ab", Account: "card", Entries: []store.AssetEntry{{ID: uuid.NewString(), Action: "Classify", Kind: "Credit"}}})
		return e
	}))
}
