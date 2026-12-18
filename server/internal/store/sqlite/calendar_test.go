package sqlite

import (
	"bytes"
	"errors"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestCalendarRace proves that acceptance and rejection cannot both consume the same invitation.
func TestCalendarRace(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	id := uuid.NewString()
	run := func(user, action string, revision int64, p *store.Plan) error {
		return d.Within(ctx, user, true, func(g store.Group) error {
			_, _, err := g.Calendar.Calendar(ctx, &store.CalendarChange{ID: id, Couple: g.Pair.ID, Revision: revision, Action: action, Plan: p})
			return err
		})
	}
	p := &store.Plan{Title: "private calendar", Date: "2026-02-01", Start: "22:00", End: "02:00", Zone: "UTC", Rhythm: "Monthly", Changes: []store.DayChange{{Anchor: "2026-02-02"}}}
	if !errors.Is(run("a", "Invite", 0, p), store.Bad) {
		t.Fatal("invalid exception accepted")
	}
	p.Changes[0].Anchor = "2026-03-01"
	must(t, run("a", "Invite", 0, p))
	var payload []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT payload FROM calendar_plans WHERE id=?", id).Scan(&payload))
	if bytes.Contains(payload, []byte(p.Title)) {
		t.Fatal("plaintext calendar")
	}
	var wg sync.WaitGroup
	var errs [2]error
	for i, action := range []string{"Accept", "Decline"} {
		wg.Go(func() { errs[i] = run("b", action, 1, nil) })
	}
	wg.Wait()
	if (errs[0] == nil) == (errs[1] == nil) || !errors.Is(errors.Join(errs[:]...), store.Conflict) {
		t.Fatal(errs)
	}
	must(t, d.Within(ctx, "c", false, func(g store.Group) error {
		book, _, err := g.Calendar.Calendar(ctx, nil)
		if len(book.Items) != 0 {
			t.Fatal("cross pair read")
		}
		return err
	}))
}
