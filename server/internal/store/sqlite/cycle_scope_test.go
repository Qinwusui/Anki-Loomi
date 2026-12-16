package sqlite

import (
	"bytes"
	"encoding/json"
	"errors"
	"reflect"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// TestScopedGrantStorage exercises existing v8 ciphertext, an in-place
// upgrade, rolling visibility without another write and replay rejection.
func TestScopedGrantStorage(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	now := time.Date(2024, 5, 31, 15, 59, 0, 0, time.UTC)
	d.now = func() time.Time { return now }
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.SetGender(ctx, "a", store.Female)
	must(t, err)
	data := store.CycleData{
		Periods: []store.CyclePeriod{{Start: "2024-02-27", End: "2024-02-29"}},
		Days:    []store.CycleDay{{Date: "2024-02-29", Note: crypto.Opaque()}},
	}
	_, _, err = d.SaveCycle(ctx, "a", 0, data)
	must(t, err)
	legacy, err := crypto.Seal(d.key, grantAAD("a", 1), []byte(p.ID))
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE cycle_books SET grant_cipher=? WHERE owner_id='a'", legacy)
	must(t, err)
	view, err := d.SharedCycle(ctx, "b")
	must(t, err)
	if view.Authorized {
		t.Fatal("unknown profile bypassed eligibility")
	}
	_, err = d.SetGender(ctx, "b", store.Male)
	must(t, err)
	view, err = d.SharedCycle(ctx, "b")
	must(t, err)
	if !view.Authorized || len(view.Days) != 0 || !reflect.DeepEqual(view.Fields, []store.CycleField{store.Period, store.Expected}) {
		t.Fatal("v8 grant was not translated conservatively")
	}
	scope := store.CycleScope{History: store.Last3, Fields: []store.CycleField{store.Period, store.Note}, OffsetMinutes: 480}
	book, notify, err := d.ShareCycleScope(ctx, "a", p.ID, 1, scope, true)
	must(t, err)
	if book.Revision != 2 || notify.ID != p.ID {
		t.Fatal("scope CAS did not publish")
	}
	var cipher []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT grant_cipher FROM cycle_books WHERE owner_id='a'").Scan(&cipher))
	if bytes.Contains(cipher, []byte(p.ID)) || bytes.Contains(cipher, []byte("last3")) {
		t.Fatal("plaintext grant")
	}
	raw, err := crypto.Open(d.key, grantAAD("a", 2), cipher)
	must(t, err)
	var saved cycleGrant
	must(t, json.Unmarshal(raw, &saved))
	if saved.Version != 2 || saved.CoupleID != p.ID || !reflect.DeepEqual(saved.Scope, scope) {
		t.Fatal("encrypted grant mismatch")
	}
	view, err = d.SharedCycle(ctx, "b")
	must(t, err)
	if !view.ClippedStart || len(view.Periods) != 1 || view.Periods[0].Start != "2024-02-29" || len(view.Days) != 1 {
		t.Fatal("inclusive rolling boundary failed")
	}
	now = now.Add(time.Minute)
	view, err = d.SharedCycle(ctx, "b")
	must(t, err)
	if view.ClippedStart || len(view.Periods) != 0 || len(view.Days) != 0 || view.VisibleFrom != "2024-03-01" {
		t.Fatal("stale rolling boundary after midnight")
	}
	_, notify, err = d.ShareCycleScope(ctx, "a", p.ID, 2, scope, false)
	must(t, err)
	if notify.ID != "" {
		t.Fatal("no-op scope change emitted a signal")
	}
	_, _, err = d.ShareCycle(ctx, "a", p.ID, 3, false)
	must(t, err)
	_, _, err = d.ShareCycleScope(ctx, "a", p.ID, 3, scope, true)
	if !errors.Is(err, store.Conflict) {
		t.Fatal("stale scope revived grant")
	}
	_, err = d.db.ExecContext(ctx, "UPDATE cycle_books SET grant_cipher=? WHERE owner_id='a'", cipher)
	must(t, err)
	view, err = d.SharedCycle(ctx, "b")
	if err == nil || view.Authorized {
		t.Fatal("scoped grant replay accepted")
	}
}
