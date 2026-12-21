package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// habitLedger keeps declined IDs out of responses while blocking stale invitations.
type habitLedger struct {
	store.HabitBook
	Closed []string
}

// loadHabits authenticates both the pair and sequence before trusting credits.
func (s *scope) loadHabits(ctx context.Context) (habitLedger, error) {
	b := habitLedger{HabitBook: store.HabitBook{Couple: s.cid, Items: []store.Habit{}}}
	var payload []byte
	var rev int64
	err := s.t.QueryRowContext(ctx, "SELECT revision,payload FROM habits WHERE couple=?", s.cid).Scan(&rev, &payload)
	if errors.Is(err, sql.ErrNoRows) {
		return b, nil
	}
	if err != nil {
		return b, fmt.Errorf("load habits: %w", err)
	}
	raw, err := crypto.Open(s.db.key, fmt.Sprintf("habits:%s:%d", s.cid, rev), payload)
	if err != nil {
		return b, fmt.Errorf("open habits: %w", err)
	}
	if err = json.Unmarshal(raw, &b); err != nil {
		return b, fmt.Errorf("decode habits: %w", err)
	}
	return b, nil
}

// saveHabits stores only the immutable rules, dated facts and replay protection.
func (s *scope) saveHabits(ctx context.Context, b habitLedger) error {
	b.Available, b.Pool, b.HabitPoints, b.ChorePoints = 0, 0, 0, 0
	raw, err := json.Marshal(b)
	if err != nil {
		return fmt.Errorf("encode habits: %w", err)
	}
	payload, err := crypto.Seal(s.db.key, fmt.Sprintf("habits:%s:%d", s.cid, b.Revision), raw)
	if err != nil {
		return fmt.Errorf("seal habits: %w", err)
	}
	return exec(ctx, s.t, `INSERT INTO habits(couple,revision,payload) VALUES(?,?,?)
 ON CONFLICT(couple) DO UPDATE SET revision=excluded.revision,payload=excluded.payload`, s.cid, b.Revision, payload)
}

// validHabit requires exactly one schedule. Dates and weekday numbers must be unique.
func validHabit(r store.HabitRule, today string) bool {
	if strings.TrimSpace(r.Title) == "" || utf8.RuneCountInString(r.Title) > 80 || utf8.RuneCountInString(r.Reward) > 120 ||
		r.Points < 0 || r.Points > 100 || r.Weekly < 0 || r.Weekly > 7 {
		return false
	}
	if r.Weekly > 0 {
		return len(r.Weekdays)+len(r.Dates) == 0
	}
	if len(r.Dates) > 0 {
		if len(r.Weekdays) > 0 || len(r.Dates) > 366 || slices.Max(r.Dates) < today {
			return false
		}
		for i, date := range r.Dates {
			if _, err := time.Parse(time.DateOnly, date); err != nil || slices.Contains(r.Dates[:i], date) {
				return false
			}
		}
		return true
	}
	for i, d := range r.Weekdays {
		if d < 1 || d > 7 || slices.Contains(r.Weekdays[:i], d) {
			return false
		}
	}
	return len(r.Weekdays) > 0
}

// markHabit counts by the original ISO week, even when entered much later.
func (s *scope) markHabit(h *store.Habit, date, today string) error {
	day, err := time.Parse(time.DateOnly, date)
	if err != nil || date < h.Start || date > today {
		return store.Bad
	}
	r := h.Rule
	if r.Weekly == 0 && !slices.Contains(r.Weekdays, (int(day.Weekday())+6)%7+1) && !slices.Contains(r.Dates, date) {
		return store.Bad
	}
	for _, p := range h.Pauses {
		if p.Actor == s.uid && date >= p.From && (p.Until == "" || date < p.Until) {
			return store.Bad
		}
	}
	monday := day.AddDate(0, 0, -((int(day.Weekday()) + 6) % 7))
	first, last := monday.Format(time.DateOnly), monday.AddDate(0, 0, 6).Format(time.DateOnly)
	count := 0
	for _, m := range h.Marks {
		if m.Actor != s.uid {
			continue
		}
		if m.Date == date {
			return store.Conflict
		}
		if m.Date >= first && m.Date <= last {
			count++
		}
	}
	delta := r.Points
	if r.Weekly > 0 && count+1 != r.Weekly {
		delta = 0
	}
	h.Marks = append(h.Marks, store.HabitMark{Actor: s.uid, Date: date, At: s.now, Delta: delta})
	return nil
}

// applyHabit changes only the caller's attendance. The other member alone may accept.
func (s *scope) applyHabit(h *store.Habit, in *store.HabitChange) error {
	if h.Rule.Zone == "" || h.Rule.Zone == "Local" {
		return store.Bad
	}
	zone, err := time.LoadLocation(h.Rule.Zone)
	if err != nil {
		return store.Bad
	}
	today := time.Unix(s.now, 0).In(zone).Format(time.DateOnly)
	if in.Action == "Invite" {
		if !validHabit(h.Rule, today) {
			return store.Bad
		}
		return nil
	}
	if in.Action == "Join" {
		if h.Owner == s.uid {
			return store.Forbidden
		}
		if h.Start != "" || !validHabit(h.Rule, today) {
			return store.Conflict
		}
		h.Start = today
		return nil
	}
	if h.Start == "" || today < h.Start {
		return store.Conflict
	}
	if in.Action == "Mark" {
		return s.markHabit(h, in.Date, today)
	}
	for i, p := range h.Pauses {
		if p.Actor == s.uid && p.Until == "" {
			if in.Action != "Resume" || today < p.From {
				return store.Conflict
			}
			h.Pauses[i].Until = today
			return nil
		}
	}
	if in.Action != "Pause" {
		return store.Conflict
	}
	h.Pauses = append(h.Pauses, store.HabitPause{Actor: s.uid, From: today})
	return nil
}

// mutateHabits uses per-plan versions for attendance and the global version for the pool.
func (s *scope) mutateHabits(b *habitLedger, in *store.HabitChange) error {
	if !s.write {
		return store.Forbidden
	}
	if in.Couple != s.cid {
		return store.Conflict
	}
	id, err := uuid.Parse(in.ID)
	if err != nil || id.String() != in.ID {
		return store.Bad
	}
	if in.Action == "Cottage" {
		return b.ChangeCottage(s.uid, s.now, in)
	}
	if in.Cottage != nil {
		return store.Bad
	}
	if in.Action == "Coupon" {
		return b.ChangeCoupon(s.uid, s.now, in)
	}
	if in.Coupon != nil {
		return store.Bad
	}
	if in.Action == "Give" {
		if in.Revision != b.Revision || in.Amount <= 0 || in.Amount > b.Available {
			return store.Conflict
		}
		for _, g := range b.Gifts {
			if g.ID == in.ID {
				return store.Conflict
			}
		}
		b.Gifts = append(b.Gifts, store.HabitGift{ID: in.ID, Actor: s.uid, At: s.now, Amount: in.Amount})
		return nil
	}
	i := slices.IndexFunc(b.Items, func(h store.Habit) bool { return h.ID == in.ID })
	if in.Action == "Invite" {
		if i >= 0 || in.Revision != 0 || slices.Contains(b.Closed, in.ID) {
			return store.Conflict
		}
		i = len(b.Items)
		b.Items = append(b.Items, store.Habit{ID: in.ID, Owner: s.uid, Rule: in.Rule})
	}
	if i < 0 || b.Items[i].Revision != in.Revision {
		return store.Conflict
	}
	h := &b.Items[i]
	if in.Action == "Cancel" || in.Action == "Decline" {
		if h.Start != "" {
			return store.Conflict
		}
		if (in.Action == "Cancel") != (h.Owner == s.uid) {
			return store.Forbidden
		}
		b.Closed = append(b.Closed, in.ID)
		b.Items = slices.Delete(b.Items, i, i+1)
		return nil
	}
	h.Revision = b.Revision + 1
	return s.applyHabit(h, in)
}

// Habits derives income and transfers within the same membership transaction as all writes.
func (s *scope) Habits(ctx context.Context, in *store.HabitChange) (store.HabitBook, bool, error) {
	b, err := s.loadHabits(ctx)
	if err != nil {
		return store.HabitBook{}, false, err
	}
	chores, _, err := s.Chores(ctx, nil)
	if err != nil {
		return store.HabitBook{}, false, err
	}
	b.Balance(s.uid, chores)
	if in != nil {
		if err = s.mutateHabits(&b, in); err != nil {
			return store.HabitBook{}, false, err
		}
		b.Revision++
		if err = s.saveHabits(ctx, b); err != nil {
			return store.HabitBook{}, false, err
		}
		b.Balance(s.uid, chores)
	}
	view := store.CottageView(s.now)
	b.Cottage.Today, b.Cottage.Catalog = view.Today, view.Catalog
	b.Coupons.Viewer = s.uid
	return b.HabitBook, in != nil, nil
}
