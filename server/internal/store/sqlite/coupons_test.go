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

// TestCouponMigration loads a sealed v34 habit book which predates the coupon field.
func TestCouponMigration(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	pair, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	raw := fmt.Sprintf(`{"couple":%q,"revision":3,"items":[{"id":"old","marks":[{"actor":"a","delta":7}]}],"gifts":[{"id":"gift","actor":"a","amount":3}]}`, pair.ID)
	data, e := crypto.Seal(d.key, "habits:"+pair.ID+":3", []byte(raw))
	must(t, e)
	_, e = d.db.ExecContext(ctx, "INSERT INTO habits(couple,revision,payload) VALUES (?,3,?)", pair.ID, data)
	must(t, e)
	_, e = d.db.ExecContext(ctx, "PRAGMA user_version=34")
	must(t, e)
	path := filepath.Join(t.TempDir(), "v34.db")
	must(t, d.Backup(ctx, path))
	restored, e := Open(ctx, path, config.Config{Master: d.key})
	must(t, e)
	defer func() { must(t, restored.Close()) }()
	var v int
	must(t, restored.db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&v))
	if v != 36 {
		t.Fatal("old server could discard debits", v)
	}
	must(t, restored.Within(ctx, "a", false, func(g store.Group) error {
		b, _, err := g.Habits.Habits(ctx, nil)
		if err == nil && (b.Available != 4 || b.Pool != 3 || b.Revision != 3) {
			t.Fatal("lost income")
		}
		return err
	}))
	// Old habit, contribution and chore clients must preserve every sealed debit.
	restored.now = func() time.Time { return time.Date(2026, 12, 18, 1, 0, 0, 0, time.UTC) }
	chore, rule, ticket, habit := uuid.NewString(), uuid.NewString(), uuid.NewString(), uuid.NewString()
	change := func(uid, id, action string, rev int64, order *store.CouponOrder) {
		t.Helper()
		must(t, restored.Within(ctx, uid, true, func(g store.Group) error {
			_, _, err := g.Habits.Habits(ctx, &store.HabitChange{ID: id, Couple: g.Pair.ID, Action: action, Revision: rev, Coupon: order,
				Rule: store.HabitRule{Title: "walk", Zone: "UTC", Weekly: 1, Points: 2}, Date: "2026-12-18", Amount: 1})
			return err
		}))
	}
	change("a", rule, "Coupon", 3, &store.CouponOrder{Kind: store.CouponPropose, Title: "walk", Cost: 4})
	change("b", rule, "Coupon", 4, &store.CouponOrder{Kind: store.CouponApprove})
	change("a", ticket, "Coupon", 5, &store.CouponOrder{Kind: store.CouponBuy, RuleID: rule})
	change("a", habit, "Invite", 0, nil)
	change("b", habit, "Join", 7, nil)
	change("a", habit, "Mark", 8, nil)
	change("a", uuid.NewString(), "Give", 9, nil)
	for rev, action := range []string{"Invite", "Accept", "Done"} {
		uid := "a"
		if rev == 1 {
			uid = "b"
		}
		must(t, restored.Within(ctx, uid, true, func(g store.Group) error {
			_, _, err := g.Chores.Chores(ctx, &store.ChoreChange{ID: chore, Couple: g.Pair.ID, Action: action, Revision: int64(rev), Title: "wash", Zone: "UTC", Interval: 1, Points: 8, Date: "2026-12-18"})
			return err
		}))
	}
	must(t, restored.Within(ctx, "a", false, func(g store.Group) error {
		b, _, err := g.Habits.Habits(ctx, nil)
		if err == nil && (b.Available != 9 || b.Pool != 4 || b.ChorePoints != 8 || b.HabitPoints != 9 || len(b.Coupons.Tickets) != 1 || len(b.Gifts) != 2) {
			t.Fatal("legacy write lost points or tickets")
		}
		return err
	}))

}

// TestCouponRace serializes old clients spending or reversing income against coupon purchases.
func TestCouponRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	d.now = func() time.Time { return time.Date(2026, 12, 18, 1, 0, 0, 0, time.UTC) }
	id, rule, ticket := uuid.NewString(), uuid.NewString(), uuid.NewString()
	chore := func(uid, action string, rev int64) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			_, _, err := g.Chores.Chores(ctx, &store.ChoreChange{ID: id, Couple: g.Pair.ID, Action: action, Revision: rev, Title: "洗衣", Zone: "UTC", Interval: 1, Points: 8, Date: "2026-12-18"})
			return err
		})
	}
	must(t, chore("a", "Invite", 0))
	must(t, chore("b", "Accept", 1))
	must(t, chore("a", "Done", 2))
	pair, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	send := func(uid, id, kind string, rev int64) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			cmd := store.HabitChange{Couple: pair.ID, ID: id, Action: "Coupon", Revision: rev}
			if kind == "Give" {
				cmd.Action, cmd.Amount = "Give", 8
			} else {
				cmd.Coupon = &store.CouponOrder{Kind: store.CouponAction(kind)}
				if kind == "Buy" {
					cmd.Coupon.RuleID = rule
				}
				if kind == "Propose" {
					cmd.Coupon.Title, cmd.Coupon.Cost = "private breakfast", 8
				}
			}
			_, _, err := g.Habits.Habits(ctx, &cmd)
			return err
		})
	}
	wantConflict := func(err error) {
		t.Helper()
		if !errors.Is(err, store.Conflict) {
			t.Fatal("expected conflict", err)
		}
	}
	read := func(uid string) store.HabitBook {
		var b store.HabitBook
		must(t, d.Within(ctx, uid, false, func(g store.Group) error {
			var err error
			b, _, err = g.Habits.Habits(ctx, nil)
			return err
		}))
		return b
	}
	race := func(ops ...func() error) {
		t.Helper()
		var wg sync.WaitGroup
		results := make([]error, len(ops))
		for i, op := range ops {
			wg.Go(func() { results[i] = op() })
		}
		wg.Wait()
		n := 0
		for _, err := range results {
			if err == nil {
				n++
			} else {
				wantConflict(err)
			}
		}
		if n != 1 {
			t.Fatal("expected one commit", results)
		}
	}
	must(t, send("a", rule, "Propose", 1))
	wantConflict(send("c", rule, "Approve", 2))
	must(t, send("b", rule, "Approve", 2))
	buyTicket := func() error { return send("a", ticket, "Buy", 3) }
	race(buyTicket, buyTicket, buyTicket, buyTicket)
	wantConflict(send("a", ticket, "Buy", 3))
	wantConflict(send("a", uuid.NewString(), "Give", 4))
	wantConflict(chore("a", "Undo", 3))
	must(t, send("a", ticket, "Gift", 4))
	use := func() error { return send("b", ticket, "Use", 5) }
	ask := func() error { return send("a", ticket, "AskRefund", 5) }
	race(use, ask, use, ask)
	pending := read("a")
	if pending.Available != 0 || len(pending.Coupons.Tickets) != 1 {
		t.Fatal("early refund or duplicate ticket")
	}
	if pending.Coupons.Tickets[0].State == store.CouponUsing {
		must(t, send("b", ticket, "Dismiss", 6))
		must(t, send("a", ticket, "AskRefund", 7))
	}
	pendingRev := read("b").Revision
	confirm := func() error { return send("b", ticket, "ConfirmRefund", pendingRev) }
	race(confirm, confirm, confirm, confirm)
	if read("a").Available != 8 || read("b").Available != 0 {
		t.Fatal("incorrect refund recipient")
	}
	ticket = uuid.NewString()
	must(t, send("a", ticket, "Buy", pendingRev+1))
	must(t, send("a", ticket, "Use", pendingRev+2))
	useRev := pendingRev + 3
	race(func() error { return send("a", ticket, "Refund", useRev) }, func() error { return send("b", ticket, "ConfirmUse", useRev) })
	b := read("a")
	if b.Revision != useRev+1 || b.Pool != 0 || read("b").Available != 0 || read("c").Available != 0 {
		t.Fatal("crossed accounts")
	}
	if b.Available == 0 {
		wantConflict(send("a", ticket, "Refund", useRev+1))
		wantConflict(chore("a", "Undo", 3))
	} else {
		if b.Available != 8 {
			t.Fatal("wrong refund")
		}
		wantConflict(send("a", ticket, "Buy", useRev+1))
		wantConflict(send("b", ticket, "ConfirmUse", useRev+1))
	}
	// Always race the same eight points, regardless of which decision committed first.
	if b.Available == 0 {
		id = uuid.NewString()
		must(t, chore("a", "Invite", 0))
		must(t, chore("b", "Accept", 1))
		must(t, chore("a", "Done", 2))
	}
	rev := read("a").Revision
	buy := func() error { return send("a", uuid.NewString(), "Buy", rev) }
	race(buy, buy, func() error { return send("a", uuid.NewString(), "Give", rev) }, func() error { return chore("a", "Undo", 3) })
	if next := read("a"); next.Available != 0 || next.Revision != rev+1 {
		t.Fatal("overspend")
	}
	var data []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM habits WHERE couple=?", pair.ID).Scan(&data))
	if bytes.Contains(data, []byte("private breakfast")) {
		t.Fatal("plaintext")
	}
}
