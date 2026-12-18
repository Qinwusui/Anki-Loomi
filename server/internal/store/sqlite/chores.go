package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// duty verifies a civil date. UTC is used only to subtract date labels, never local instants.
func duty(v *store.Chore, date, uid string) (time.Time, error) {
	day, err := time.Parse(time.DateOnly, date)
	if err != nil || date < v.Start || date > "9999-12-24" {
		return time.Time{}, store.Bad
	}
	anchor, err := time.Parse(time.DateOnly, v.Start)
	if err != nil {
		return time.Time{}, store.Conflict
	}
	days := (day.Unix() - anchor.Unix()) / 86400
	if days%int64(v.Interval) != 0 {
		return time.Time{}, store.Bad
	}
	ownerTurn := (days/int64(v.Interval))%2 == 0
	ownerTurn = ownerTurn != slices.Contains(v.Swaps, date)
	if ownerTurn != (uid == v.Owner) {
		return time.Time{}, store.Forbidden
	}
	return day, nil
}

// lastDuty includes reversals, so a redo retains the original points rather than the current rate.
func lastDuty(v *store.Chore, date string) *store.ChoreEntry {
	for i := len(v.Entries) - 1; i >= 0; i-- {
		if v.Entries[i].Date == date {
			return &v.Entries[i]
		}
	}
	return nil
}

// recordDuty changes status and credits atomically in the sealed plan. No balance is client supplied.
func (s *scope) recordDuty(v *store.Chore, in *store.ChoreChange, today string) error {
	if _, err := duty(v, in.Date, s.uid); err != nil {
		return err
	}
	if in.Date > today {
		return store.Bad
	}
	p := v.Pending
	if p != nil && p.Action == "Swap" && (p.Date == in.Date || p.Next == in.Date) {
		if p.Date >= today {
			return store.Conflict
		}
		v.Pending = nil
	}
	prev := lastDuty(v, in.Date)
	e := store.ChoreEntry{Revision: v.Revision, Date: in.Date, Actor: s.uid, At: s.now, Action: in.Action, Rule: v.Rule, Points: v.Points}
	if prev != nil && prev.Action != "Skip" {
		e.Points, e.Rule = prev.Points, prev.Rule
	}
	switch in.Action {
	case "Skip":
		if prev != nil {
			return store.Conflict
		}
	case "Done":
		if prev != nil && prev.Action == "Done" {
			return store.Conflict
		}
		e.Delta = e.Points
	case "Undo":
		if prev == nil || prev.Actor != s.uid || prev.Action != "Done" {
			return store.Conflict
		}
		e.Delta = -prev.Delta
	default:
		return store.Bad
	}
	v.Entries = append(v.Entries, e)
	return nil
}

// answerChore binds acceptance to both the actor and the reviewed version. An expired swap cannot apply.
func (s *scope) answerChore(v *store.Chore, action, today string) error {
	p := v.Pending
	if p == nil {
		return store.Conflict
	}
	if (action == "Cancel") != (p.Actor == s.uid) {
		return store.Forbidden
	}
	if action == "Accept" {
		switch p.Action {
		case "Invite", "Propose":
			if p.Action == "Invite" {
				v.Start = today
			}
			v.Points, v.Rule = p.Points, v.Revision
		case "Swap":
			if p.Date < today || lastDuty(v, p.Date) != nil || lastDuty(v, p.Next) != nil {
				return store.Conflict
			}
			v.Swaps = append(v.Swaps, p.Date, p.Next)
		default:
			return store.Bad
		}
	}
	v.Pending = nil
	return nil
}

// applyChore guards every state transition. Only the accepting member starts the schedule.
func (s *scope) applyChore(v *store.Chore, in *store.ChoreChange) error {
	if v.End != "" {
		return store.Conflict
	}
	if in.Action == "Invite" {
		if v.Revision != 1 {
			return store.Conflict
		}
		if !validTodo(&store.Todo{Title: in.Title}) || in.Zone == "" || in.Zone == "Local" || (in.Interval != 1 && in.Interval != 7) {
			return store.Bad
		}
		v.Title, v.Zone, v.Interval = in.Title, in.Zone, in.Interval
	}
	zone, err := time.LoadLocation(v.Zone)
	if err != nil {
		return store.Bad
	}
	today := time.Unix(s.now, 0).In(zone).Format(time.DateOnly)
	switch in.Action {
	case "Accept", "Cancel", "Decline":
		return s.answerChore(v, in.Action, today)
	case "Invite", "Propose":
		if v.Pending != nil {
			return store.Conflict
		}
		if in.Points < 0 || in.Points > 100 {
			return store.Bad
		}
		if in.Action == "Propose" && in.Points == v.Points {
			return store.Conflict
		}
		v.Pending = &store.ChoreProposal{Actor: s.uid, Action: in.Action, Points: in.Points}
		return nil
	}
	if v.Start == "" {
		return store.Conflict
	}
	switch in.Action {
	case "Swap":
		day, e := duty(v, in.Date, s.uid)
		if e != nil {
			return e
		}
		next := day.AddDate(0, 0, v.Interval).Format(time.DateOnly)
		if in.Date < today || v.Pending != nil || lastDuty(v, in.Date) != nil || lastDuty(v, next) != nil ||
			slices.Contains(v.Swaps, in.Date) || slices.Contains(v.Swaps, next) {
			return store.Conflict
		}
		v.Pending = &store.ChoreProposal{Actor: s.uid, Action: "Swap", Date: in.Date, Next: next}
	case "Skip", "Done", "Undo":
		return s.recordDuty(v, in, today)
	case "End":
		v.End, v.Pending = today, nil
	default:
		return store.Bad
	}
	return nil
}

// openChore authenticates the pair, source and revision before exposing the signed history.
func (s *scope) openChore(id string, rev int64, data []byte) (store.Chore, error) {
	var v store.Chore
	raw, err := crypto.Open(s.db.key, fmt.Sprintf("chores:%s:%s:%d", s.cid, id, rev), data)
	if err != nil {
		return v, fmt.Errorf("open chore: %w", err)
	}
	err = json.Unmarshal(raw, &v)
	return v, err
}

// changeChore rejects stale replay even after undo. Declining an initial invitation leaves a tombstone.
func (s *scope) changeChore(ctx context.Context, in *store.ChoreChange) error {
	if !s.write {
		return store.Forbidden
	}
	if s.cid != in.Couple {
		return store.Conflict
	}
	id, err := uuid.Parse(in.ID)
	if err != nil || id.String() != in.ID || in.Revision < 0 {
		return store.Bad
	}
	var payload []byte
	var rev int64
	v := store.Chore{ID: in.ID, Owner: s.uid}
	err = s.t.QueryRowContext(ctx, "SELECT revision,payload FROM chores WHERE couple=? AND id=?", s.cid, in.ID).Scan(&rev, &payload)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		if in.Action != "Invite" || in.Revision != 0 {
			return store.Conflict
		}
	case err != nil:
		return fmt.Errorf("load chore: %w", err)
	case rev != in.Revision || payload == nil:
		return store.Conflict
	default:
		v, err = s.openChore(in.ID, rev, payload)
		if err != nil {
			return err
		}
	}
	v.Revision = rev + 1
	if err = s.applyChore(&v, in); err != nil {
		return err
	}
	payload = nil
	if v.Start != "" || v.Pending != nil {
		raw, e := json.Marshal(v)
		if e != nil {
			return e
		}
		payload, e = crypto.Seal(s.db.key, fmt.Sprintf("chores:%s:%s:%d", s.cid, v.ID, v.Revision), raw)
		if e != nil {
			return fmt.Errorf("seal chore: %w", e)
		}
	}
	return exec(ctx, s.t, `INSERT INTO chores(couple,id,revision,payload) VALUES(?,?,?,?)
 ON CONFLICT(couple,id) DO UPDATE SET revision=excluded.revision,payload=excluded.payload`, s.cid, v.ID, v.Revision, payload)
}

// Chores reads all current and archived rotations in the same membership transaction as the write.
func (s *scope) Chores(ctx context.Context, in *store.ChoreChange) (book store.ChoreBook, changed bool, err error) {
	book = store.ChoreBook{Couple: s.cid, Items: []store.Chore{}}
	if in != nil {
		if err = s.changeChore(ctx, in); err != nil {
			return book, false, err
		}
	}
	rows, err := s.t.QueryContext(ctx, "SELECT id,revision,payload FROM chores WHERE couple=? AND payload IS NOT NULL ORDER BY id", s.cid)
	if err != nil {
		return book, false, fmt.Errorf("read chores: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var id string
		var rev int64
		var payload []byte
		if err = rows.Scan(&id, &rev, &payload); err != nil {
			return book, false, err
		}
		v, e := s.openChore(id, rev, payload)
		if e != nil {
			return book, false, e
		}
		book.Items = append(book.Items, v)
	}
	if in != nil && (in.Action == "Undo" || in.Action == "Done") {
		// A contribution is final. Reversing income cannot leave the caller overdrawn.
		ledger, e := s.loadHabits(ctx)
		if e != nil {
			return book, false, e
		}
		ledger.Balance(s.uid, book)
		if ledger.Available < 0 {
			return book, false, store.Conflict
		}
		// Even a reversal followed by a redo must invalidate earlier contribution previews.
		ledger.Revision++
		if e = s.saveHabits(ctx, ledger); e != nil {
			return book, false, e
		}
	}
	return book, in != nil, rows.Err()
}
