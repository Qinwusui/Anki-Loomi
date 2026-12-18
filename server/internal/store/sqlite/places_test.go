package sqlite

import (
	"bytes"
	"com.anki.loomi/server/internal/store"
	"errors"
	"sync"
	"testing"
)

// TestPlaceRevision checks concurrent previews, encrypted storage, pair isolation and breakup.
func TestPlaceRevision(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	var pair string
	must(t, d.Within(ctx, "a", true, func(g store.Group) error { pair = g.Pair.ID; return nil }))
	_, err := d.db.ExecContext(ctx, `INSERT INTO finance_accounts VALUES('one',?,NULL,'shared','one',0,'CNY',0,'a');
 INSERT INTO finance_transactions VALUES('pay',?,'one',NULL,'shared','a','expense',100,'','',NULL,1,1)`, pair, pair)
	must(t, err)
	patch := store.PlaceChange{Couple: pair, Transaction: "pay", Label: "private-place"}
	write := func(uid string) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			_, _, e := g.Finance.Places(ctx, &patch)
			return e
		})
	}
	if !errors.Is(write("c"), store.Forbidden) {
		t.Fatal("other pair wrote")
	}
	var wg sync.WaitGroup
	var errs [2]error
	for i := range errs {
		wg.Go(func() { errs[i] = write("a") })
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	var cipher []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM finance_places WHERE tx='pay'").Scan(&cipher))
	if len(cipher) == 0 || bytes.Contains(cipher, []byte(patch.Label)) {
		t.Fatal("plaintext")
	}
	must(t, d.Within(ctx, "c", false, func(g store.Group) error {
		v, _, e := g.Finance.Places(ctx, nil)
		if len(v.Items) > 0 {
			t.Fatal("other pair read")
		}
		return e
	}))
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", pair)
	must(t, err)
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM finance_places").Scan(&count))
	if count != 0 {
		t.Fatal("retained after unpair")
	}
}
