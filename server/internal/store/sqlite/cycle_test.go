package sqlite

import (
	"bytes"
	"database/sql"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// TestCycleMigration preserves a v7 account, its session, credentials and pair.
func TestCycleMigration(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "v7.db")
	old, err := sql.Open("sqlite", path)
	must(t, err)
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006, migration007} {
		_, err = old.ExecContext(ctx, migration)
		must(t, err)
	}
	password := crypto.Opaque()
	hash, err := crypto.Password(ctx, password)
	must(t, err)
	_, err = old.ExecContext(ctx, `INSERT INTO users(id,email,password_hash,nickname,created_at) VALUES('a','a',?,'original',0),('b','b',?,'other',0)`, hash, hash)
	must(t, err)
	_, err = old.ExecContext(ctx, `INSERT INTO couples(id,user_a_id,user_b_id,status,created_at) VALUES ('ab','a','b','active',0);
 INSERT INTO user_sessions(id,user_id,device_id,refresh_token_hash,expires_at) VALUES('old','a','phone',?,?)`, crypto.Opaque(), time.Now().Add(time.Hour).Unix())
	must(t, err)
	must(t, old.Close())
	d, err := Open(ctx, path, config.Config{Master: []byte(crypto.Opaque()[:32])})
	must(t, err)
	t.Cleanup(func() { must(t, d.Close()) })
	user, err := d.Authenticate(ctx, "a", "old", "phone")
	must(t, err)
	if user.Gender != "" || user.Nickname != "original" {
		t.Fatal("legacy profile not preserved")
	}
	user, saved, err := d.Credentials(ctx, "a")
	must(t, err)
	ok, err := crypto.Verify(ctx, password, saved)
	must(t, err)
	if !ok || user.Gender != "" {
		t.Fatal("legacy credentials not preserved")
	}
	_, err = d.Login(ctx, store.Session{ID: "fresh", User: user, DeviceID: "tablet", Hash: crypto.Opaque()}, saved)
	must(t, err)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	if p.PartnerID != "b" {
		t.Fatal("pair not preserved")
	}
	if _, err = d.Cycle(ctx, "a"); !errors.Is(err, store.Forbidden) {
		t.Fatal("unknown user got private history")
	}
	_, err = d.SetGender(ctx, "a", store.Female)
	must(t, err)
	user, err = d.Authenticate(ctx, "a", "old", "phone")
	must(t, err)
	if user.Gender != store.Female {
		t.Fatal("old session missed completion")
	}
}

// TestCycleConcurrentWriters checks first-choice locking and shared CAS for edits and grants.
func TestCycleConcurrentWriters(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	race := func(first, second func() error) {
		t.Helper()
		var wg sync.WaitGroup
		start := make(chan struct{})
		var results [2]error
		for i, fn := range []func() error{first, second} {
			wg.Go(func() { <-start; results[i] = fn() })
		}
		close(start)
		wg.Wait()
		wins, conflicts := 0, 0
		for _, err := range results {
			if err == nil {
				wins++
			} else if errors.Is(err, store.Conflict) {
				conflicts++
			}
		}
		if wins != 1 || conflicts != 1 {
			t.Fatal("expected one success and one conflict")
		}
	}
	race(func() error { _, err := d.SetGender(ctx, "b", store.Female); return err }, func() error { _, err := d.SetGender(ctx, "b", store.Male); return err })
	_, err = d.SetGender(ctx, "a", store.Female)
	must(t, err)
	race(func() error {
		_, _, err := d.SaveCycle(ctx, "a", 0, store.CycleData{Periods: []store.CyclePeriod{}, Days: []store.CycleDay{}, Paused: true})
		return err
	}, func() error { _, _, err := d.ShareCycle(ctx, "a", p.ID, 0, true); return err })
	got, err := d.Cycle(ctx, "a")
	must(t, err)
	if got.Revision != 1 || got.Paused == got.Sharing {
		t.Fatal("stale mutation changed the snapshot")
	}
}

// TestCycleEncryption rejects ciphertext copied to a different owner's row and
// confirms the grant cannot be replayed after a successful revocation.
func TestCycleEncryption(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	for _, uid := range []string{"a", "b"} {
		_, err := d.SetGender(ctx, uid, store.Female)
		must(t, err)
	}
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	note := crypto.Opaque()
	date := "2000-01-01"
	data := store.CycleData{Periods: []store.CyclePeriod{{Start: date}}, Days: []store.CycleDay{{Date: date, Note: note}}}
	_, _, err = d.SaveCycle(ctx, "a", 0, data)
	must(t, err)
	_, _, err = d.ShareCycle(ctx, "a", p.ID, 1, true)
	must(t, err)
	var encrypted, grant []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT book_cipher,grant_cipher FROM cycle_books WHERE owner_id='a'").Scan(&encrypted, &grant))
	if len(encrypted) == 0 || len(grant) == 0 || bytes.Contains(encrypted, []byte(note)) || bytes.Contains(encrypted, []byte(date)) || bytes.Contains(grant, []byte(p.ID)) {
		t.Fatal("unencrypted data")
	}
	_, err = d.db.ExecContext(ctx, "INSERT INTO cycle_books(owner_id,revision,book_cipher) VALUES('b',2,?)", encrypted)
	must(t, err)
	if _, err = d.Cycle(ctx, "b"); err == nil {
		t.Fatal("cross-account decryption accepted")
	}
	_, _, err = d.ShareCycle(ctx, "a", p.ID, 2, false)
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE cycle_books SET grant_cipher=? WHERE owner_id='a'", grant)
	must(t, err)
	if view, err := d.PartnerCycle(ctx, "b"); err == nil || view.Authorized {
		t.Fatal("old grant replay accepted")
	}
	_, err = d.Pair(ctx, "a", "unbind", "")
	must(t, err)
}

// TestCycleRebind invalidates both grants and pending requests, even if the
// same people cancel cooling or re-pair under a different relationship ID.
func TestCycleRebind(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	now := time.Now()
	d.now = func() time.Time { return now }
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	for _, uid := range []string{"a", "b"} {
		_, err = d.SetGender(ctx, uid, store.Female)
		must(t, err)
	}
	_, _, err = d.ShareCycle(ctx, "a", p.ID, 0, true)
	must(t, err)
	_, err = d.Pair(ctx, "b", "unbind", "")
	must(t, err)
	_, err = d.Pair(ctx, "a", "cancel", "")
	must(t, err)
	if _, _, err = d.ShareCycle(ctx, "b", p.ID, 0, true); !errors.Is(err, store.Conflict) {
		t.Fatal("late initial grant accepted")
	}
	for _, uid := range []string{"a", "b"} {
		b, err := d.Cycle(ctx, uid)
		must(t, err)
		if b.Sharing {
			t.Fatal("grant survived cancellation")
		}
		_, _, err = d.ShareCycle(ctx, uid, p.ID, b.Revision, true)
		must(t, err)
	}
	_, err = d.Pair(ctx, "b", "unbind", "")
	must(t, err)
	now = now.Add(25 * time.Hour)
	invite, err := d.Pair(ctx, "a", "invite", "")
	must(t, err)
	_, err = d.Pair(ctx, "b", "join", invite.InviteCode)
	must(t, err)
	for _, uid := range []string{"a", "b"} {
		view, err := d.PartnerCycle(ctx, uid)
		must(t, err)
		if view.Authorized {
			t.Fatal("rebind inherited consent")
		}
		b, err := d.Cycle(ctx, uid)
		must(t, err)
		if _, _, err = d.ShareCycle(ctx, uid, p.ID, b.Revision, true); !errors.Is(err, store.Conflict) {
			t.Fatal("old pair grant accepted")
		}
	}
}
