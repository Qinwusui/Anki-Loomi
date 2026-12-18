package sqlite

import (
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"

	"errors"
	"github.com/google/uuid"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"
)

func must(t *testing.T, e error) {
	t.Helper()
	if e != nil {
		t.Fatal(e)
	}
}
func fixture(t *testing.T) *DB {
	ctx := t.Context()
	d, e := Open(ctx, filepath.Join(t.TempDir(), "loomi.db"), config.Config{Master: []byte(crypto.Opaque()[:32])})
	must(t, e)
	t.Cleanup(func() { must(t, d.Close()) })
	for _, user := range []string{"a", "b", "c", "d"} {
		_, e = d.db.ExecContext(ctx, "INSERT INTO users(id,email,password_hash,created_at) VALUES(?,?,?,0)", user, user, crypto.Opaque())
		must(t, e)
	}
	for _, pair := range []string{"ab", "cd"} {
		p, e := d.Pair(ctx, pair[:1], "invite", "")
		must(t, e)
		_, e = d.Pair(ctx, pair[1:], "join", p.InviteCode)
		must(t, e)
	}
	return d
}
func TestMigrationWALAndOnlineBackup(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	for k, want := range map[string]string{"journal_mode": "wal", "foreign_keys": "1", "busy_timeout": "5000", "user_version": "26"} {
		var got string
		must(t, d.db.QueryRowContext(ctx, "PRAGMA "+k).Scan(&got))
		if got != want {
			t.Fatalf("%s = %s", k, got)
		}
	}
	path := filepath.Join(t.TempDir(), "snapshot.db")
	must(t, d.Backup(ctx, path))
	restored, e := Open(ctx, path, config.Config{})
	must(t, e)
	defer restored.Close()
	p, e := restored.Pair(ctx, "a", "get", "")
	must(t, e)
	if p.B != "b" {
		t.Fatal("lost pairing")
	}
}
func TestCoolingArchiveAndCapsule(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	now := time.Unix(1800000000, 0)
	d.now = func() time.Time { return now }
	capsule := store.Entry{UnlockAt: now.Unix() + 1, Content: "future"}
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		rows, e := g.Social.Entries(ctx, "ldr/capsules", &capsule)
		if e == nil && rows[0]["content"] != nil {
			t.Fatal("early disclosure")
		}
		return e
	}))
	p, e := d.Pair(ctx, "a", "unbind", "")
	must(t, e)
	if p.CoolingUntil != now.Unix()+86400 {
		t.Fatal("deadline")
	}
	for _, uid := range []string{"a", "b"} {
		e = d.Within(ctx, uid, true, func(g store.Group) error { t.Fatal("write during cooling"); return nil })
		if !errors.Is(e, store.Cooling) {
			t.Fatal(e)
		}
	}
	_, e = d.Pair(ctx, "b", "cancel", "")
	must(t, e)
	_, e = d.Pair(ctx, "b", "unbind", "")
	must(t, e)
	now = now.Add(86399 * time.Second)
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		rows, e := g.Social.Entries(ctx, "ldr/capsules", nil)
		if e == nil && rows[0]["content"] != "future" {
			t.Fatal("still locked")
		}
		return e
	}))
	now = now.Add(time.Second)
	for _, uid := range []string{"a", "b"} {
		if _, e = d.Pair(ctx, uid, "get", ""); !errors.Is(e, store.Missing) {
			t.Fatal("still paired", e)
		}
		_, e = d.Pair(ctx, uid, "invite", "")
		must(t, e)
	}
	var status string
	must(t, d.db.QueryRowContext(ctx, "SELECT status FROM couples WHERE id=?", p.ID).Scan(&status))
	if status != "archived" {
		t.Fatal(status)
	}
}
func TestReactionTreeIsolation(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	var post, parent string
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		rows, e := g.Social.Posts(ctx, &store.Post{Title: "test"})
		if e != nil {
			return e
		}
		post = rows[0]["id"].(string)
		for range 12 {
			rows, e = g.Social.Reactions(ctx, post, &store.Reaction{ReactionType: "reply", Content: "text", ParentID: parent})
			if e != nil {
				return e
			}
			parent = rows[0]["id"].(string)
		}
		return nil
	}))
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		r, e := g.Social.Reactions(ctx, post, nil)
		if e == nil && (len(r) != 12 || r[11]["depth"] != int64(11)) {
			t.Fatal("invalid tree")
		}
		return e
	}))
	e := d.Within(ctx, "c", true, func(g store.Group) error { _, e := g.Social.Reactions(ctx, post, nil); return e })
	if !errors.Is(e, store.Missing) {
		t.Fatal("cross-pair access", e)
	}
}
func TestThreePoolsAndTransfer(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	account := func(uid, pool string) string {
		var aid string
		must(t, d.Within(ctx, uid, true, func(g store.Group) error {
			rows, e := g.Finance.Accounts(ctx, &store.Account{Name: "test", PoolType: pool})
			if e == nil {
				aid = rows[0]["id"].(string)
			}
			return e
		}))
		return aid
	}
	a, b, shared := account("a", "personal"), account("b", "personal"), account("a", "shared")
	tx := func(uid, aid, to, kind string) error {
		return d.Within(ctx, uid, true, func(g store.Group) error {
			r, e := g.Finance.Transactions(ctx, &store.Transaction{AccountID: aid, ToAccountID: to, TxType: kind, AmountCents: 123})
			if e == nil && r[0]["operator_id"] != uid {
				t.Fatal("operator")
			}
			return e
		})
	}
	must(t, tx("a", a, "", "income"))
	must(t, tx("b", b, "", "income"))
	must(t, tx("a", shared, "", "income"))
	must(t, tx("b", shared, "", "income"))
	for _, e := range []error{tx("b", a, "", "expense"), tx("a", b, "", "income"), tx("a", shared, b, "transfer")} {
		if !errors.Is(e, store.Forbidden) {
			t.Fatal("owner bypass", e)
		}
	}
	must(t, tx("b", shared, b, "transfer"))
	for _, uid := range []string{"a", "b"} {
		must(t, d.Within(ctx, uid, false, func(g store.Group) error {
			r, e := g.Finance.Accounts(ctx, nil)
			if e == nil && (len(r) != 3 || r[1]["balance_cents"] != int64(246) || r[2]["balance_cents"] != int64(123)) {
				t.Fatal("balances")
			}
			return e
		}))
	}
}
func TestConcurrentMessageIdempotency(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	send := func(client string) error {
		return d.Within(ctx, "a", true, func(g store.Group) error {
			_, _, e := g.Chat.Send(ctx, store.Message{ClientMsgID: client, MsgType: "text", ContentMD: "hi"})
			return e
		})
	}
	if !errors.Is(send(uuid.NewString()), store.Bad) {
		t.Fatal("UUIDv4 accepted")
	}
	var wg sync.WaitGroup
	for range 10 {
		k, e := uuid.NewV7()
		must(t, e)
		for range 2 {
			wg.Go(func() {
				if e := send(k.String()); e != nil {
					t.Error(e)
				}
			})
		}
	}
	wg.Wait()
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		r, e := g.Chat.History(ctx, 2)
		if e != nil {
			return e
		}
		var seq []int64
		for _, m := range r {
			seq = append(seq, m["seq"].(int64))
		}
		if !slices.Equal(seq, []int64{3, 4, 5, 6, 7, 8, 9, 10}) {
			t.Fatal(seq)
		}
		return nil
	}))
}
