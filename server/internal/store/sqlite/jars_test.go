package sqlite

import (
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"errors"
	"github.com/google/uuid"
	"sync"
	"testing"
)

// TestJarGoal checks owner-only disclosure, CAS and source deletion without losing shared amounts.
func TestJarGoal(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	var pair string
	must(t, d.Within(ctx, "a", false, func(g store.Group) error { pair = g.Pair.ID; return nil }))
	sealed, e := d.sealLife(pair, life.Draft{ID: "goal", Feature: life.Wish, GoalCents: 800, MonthlyCents: 10, SavedCents: 400, Note: "hidden"})
	must(t, e)
	_, e = d.db.ExecContext(ctx, "INSERT INTO life_drafts(id,couple,owner,feature,testing,created,payload) VALUES('goal',?,'a','wish',0,1,?)", pair, sealed)
	must(t, e)
	save := func(who string, amount int64) error {
		item := store.JarItem{ID: uuid.NewString(), Kind: "Open", Currency: "CNY", User: who, Goal: "goal", Amount: amount, Monthly: 10, Name: "shared"}
		return d.Within(ctx, who, true, func(g store.Group) error {
			_, _, err := g.Finance.Jars(ctx, &store.JarPatch{Couple: pair, Items: []store.JarItem{item}})
			return err
		})
	}
	if !errors.Is(save("b", 800), store.Forbidden) || !errors.Is(save("c", 800), store.Conflict) || !errors.Is(save("a", 801), store.Conflict) {
		t.Fatal("goal exposure")
	}
	var wg sync.WaitGroup
	var errs [2]error
	for i := range errs {
		wg.Go(func() { errs[i] = save("a", 800) })
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	_, e = d.db.ExecContext(ctx, "DELETE FROM life_drafts WHERE id='goal'")
	must(t, e)
	for _, uid := range []string{"b", "c"} {
		must(t, d.Within(ctx, uid, false, func(g store.Group) error {
			book, _, err := g.Finance.Jars(ctx, nil)
			if uid == "b" && (len(book.Items) != 1 || book.Items[0].Amount != 800 || book.Items[0].Goal != "") || uid == "c" && len(book.Items) != 0 {
				t.Fatal("goal reference")
			}
			return err
		}))
	}
}

// TestJarConcurrentWithdrawal verifies that the losing operation cannot overdraw on retry.
func TestJarConcurrentWithdrawal(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	var pair string
	jar := uuid.NewString()
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		pair = g.Pair.ID
		return nil
	}))
	_, err := d.db.ExecContext(ctx, `INSERT INTO finance_accounts VALUES('one',?,NULL,'shared','one',0,'CNY',0,'a'),('two',?,NULL,'shared','two',0,'CNY',0,'a');
 INSERT INTO finance_transactions VALUES('pay',?,'one','two','shared','a','transfer',100,'','',NULL,1,1),
 ('a',?,'two','one','shared','a','transfer',80,'','',NULL,2,2),('b',?,'two','one','shared','b','transfer',80,'','',NULL,2,2);
 INSERT INTO wish_items VALUES('wish',?,'b','shared',0,1)`, pair, pair, pair, pair, pair, pair)
	must(t, err)
	patch := func(uid string, revision int, items ...store.JarItem) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			_, _, err := g.Finance.Jars(ctx, &store.JarPatch{Couple: pair, Revision: revision, Items: items})
			return err
		})
	}
	open := store.JarItem{ID: jar, User: "a", Kind: "Open", Name: "trip", Amount: 400, Currency: "CNY", Wish: "wish"}
	pay := store.JarItem{ID: uuid.NewString(), User: "a", Kind: "Deposit", Jar: jar, Amount: 100, Transfer: "pay"}
	must(t, patch("a", 0, open, pay))
	var wg sync.WaitGroup
	var errs [2]error
	var operations [2]store.JarItem
	for i, uid := range []string{"a", "b"} {
		operations[i] = store.JarItem{ID: uuid.NewString(), User: uid, Kind: "Withdraw", Jar: jar, Amount: 80, Transfer: uid}
		wg.Go(func() { errs[i] = patch(uid, 2, operations[i]) })
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	for i, err := range errs {
		if err != nil && !errors.Is(patch(operations[i].User, 3, operations[i]), store.Conflict) {
			t.Fatal("overdraft")
		}
	}
	detach := store.JarItem{ID: uuid.NewString(), User: "a", Kind: "Detach", Jar: jar}
	duplicate := pay
	duplicate.ID = uuid.NewString()
	if !errors.Is(patch("a", 3, detach, duplicate), store.Conflict) {
		t.Fatal("duplicate transfer")
	}
	// Failure after unlink must roll the unlink back, too.
	must(t, patch("a", 3, detach))
}
