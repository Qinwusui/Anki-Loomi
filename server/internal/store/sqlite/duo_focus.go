package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// duoScope binds both identities to the membership transaction.
type duoScope struct {
	*scope
	peer   string
	active bool
}

// offer rotates the key even on cancellation to invalidate stale commands.
func (s *scope) offer(ctx context.Context, q *store.DuoRequest) error {
	key := id()
	var title []byte
	var minutes int
	var expires int64
	if q != nil {
		var err error
		title, err = crypto.Seal(s.db.key, "focus:"+s.cid+":"+key, []byte(q.Title))
		if err != nil {
			return fmt.Errorf("seal focus invite: %w", err)
		}
		minutes, expires = q.Minutes, s.now+300
	}
	return exec(ctx, s.t, `INSERT INTO focus_invites VALUES(?,?,?,?,?,?)
 ON CONFLICT(couple) DO UPDATE SET generation=excluded.generation,sender=excluded.sender,minutes=excluded.minutes,title=excluded.title,expires=excluded.expires`, s.cid, key, s.uid, minutes, title, expires)
}

// focusState reads real timers even when the original client did not create a duo.
func (s *scope) focusState(ctx context.Context) (state store.DuoState, resultErr error) {
	r := store.DuoState{Couple: s.cid, Now: s.now, Active: []store.FocusTimer{}}
	var f store.FocusOffer
	var sealed []byte
	err := s.t.QueryRowContext(ctx, `SELECT generation,coalesce(sender,''),minutes,title,coalesce(expires,0) FROM focus_invites WHERE couple=?`, s.cid).Scan(&r.Key, &f.Sender, &f.Minutes, &sealed, &f.Expires)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return r, fmt.Errorf("read invitation: %w", err)
	}
	if f.Expires > s.now {
		raw, err := crypto.Open(s.db.key, "focus:"+s.cid+":"+r.Key, sealed)
		if err != nil {
			return r, fmt.Errorf("open focus invite: %w", err)
		}
		f.Title = string(raw)
		r.Invite = &f
	}
	var done store.FocusFinish
	err = s.t.QueryRowContext(ctx, `SELECT id,ends_at,local,marked FROM focus_sessions JOIN focus_members ON id=timer
 WHERE couple_id=? AND user_id=? AND active=1 AND ends_at<=? AND run<>'' AND mode IN ('Together','Solo')
 ORDER BY ends_at DESC LIMIT 1`, s.cid, s.uid, s.now).Scan(&done.ID, &done.End, &done.Local, &done.Marked)
	if err == nil {
		r.Finished = &done
	} else if !errors.Is(err, sql.ErrNoRows) {
		return r, fmt.Errorf("read focus finish: %w", err)
	}
	rows, err := s.t.QueryContext(ctx, `SELECT id,user_id,title,typeof(title)='blob',ends_at,active,created_at,coalesce(mode,'Solo')
 FROM focus_sessions LEFT JOIN focus_members ON timer=id WHERE couple_id=? AND active=1 AND ends_at>?`, s.cid, s.now)
	if err != nil {
		return r, fmt.Errorf("read timers: %w", err)
	}
	defer func() { resultErr = errors.Join(resultErr, rows.Close()) }()
	for rows.Next() {
		var row store.FocusTimer
		var mode store.DuoMode
		var encrypted bool
		var title []byte
		if err := rows.Scan(&row.ID, &row.User, &title, &encrypted, &row.EndsAt, &row.Active, &row.Created, &mode); err != nil {
			return r, fmt.Errorf("read timer: %w", err)
		}
		if encrypted {
			title, err = crypto.Open(s.db.key, "timer:"+s.cid+":"+row.ID, title)
			if err != nil {
				return r, fmt.Errorf("open timer: %w", err)
			}
		}
		row.Title = string(title)
		if row.User == s.uid {
			r.Mine, r.Mode = row.ID, mode
		}
		r.Active = append(r.Active, row)
	}
	return r, rows.Err()
}

// startTimer writes a sealed blob while leaving pre-upgrade text rows readable.
func (s *scope) startTimer(ctx context.Context, timer, user, title string, end int64) error {
	sealed, err := crypto.Seal(s.db.key, "timer:"+s.cid+":"+timer, []byte(title))
	if err != nil {
		return fmt.Errorf("seal timer: %w", err)
	}
	return exec(ctx, s.t, "INSERT INTO focus_sessions VALUES(?,?,?,?,?,1,?)", timer, s.cid, user, sealed, end, s.now)
}

// legacyFocus preserves the original array response, including its field names.
func (s *scope) legacyFocus(ctx context.Context, start bool, x *store.Entry) (store.Rows, error) {
	// No timer ID is supplied by older clients. Only allow them to change a plain
	// legacy personal timer. New timers always carry a focus_members guard.
	var guarded bool
	if err := s.t.QueryRowContext(ctx, `SELECT EXISTS(
 SELECT 1 FROM focus_sessions JOIN focus_members ON timer=id
 WHERE couple_id=? AND user_id=? AND active=1 AND ends_at>?)`, s.cid, s.uid, s.now).Scan(&guarded); err != nil {
		return nil, fmt.Errorf("check legacy focus: %w", err)
	}
	if guarded {
		return nil, store.Conflict
	}
	if err := s.personalFocus(ctx, start, x); err != nil {
		return nil, err
	}
	state, err := s.focusState(ctx)
	if err != nil {
		return nil, err
	}
	rows := make(store.Rows, 0, len(state.Active))
	for _, row := range state.Active {
		rows = append(rows, store.Row{"id": row.ID, "user_id": row.User, "title": row.Title, "active": row.Active, "ends_at": row.EndsAt, "created_at": row.Created})
	}
	return rows, nil
}

// personalFocus handles both legacy commands and guarded stops, preserving completed sessions.
func (s *scope) personalFocus(ctx context.Context, start bool, x *store.Entry) error {
	r, err := s.focusState(ctx)
	if err != nil {
		return err
	}
	if start && (r.Mode == store.Together || r.Mode == store.Choice) {
		return store.Conflict
	}
	if start && x.EndsAt <= s.now {
		return store.Bad
	}
	if r.Mine != "" {
		if err := exec(ctx, s.t, `UPDATE focus_members SET mode=CASE WHEN timer=? THEN 'Left' ELSE 'Choice' END
    WHERE run=(SELECT run FROM focus_members WHERE timer=?) AND (timer=? OR mode='Together')`, r.Mine, r.Mine, r.Mine); err != nil {
			return err
		}
		if err := exec(ctx, s.t, "UPDATE focus_sessions SET active=0 WHERE id=?", r.Mine); err != nil {
			return err
		}
	}
	if !start && r.Mine == "" {
		return nil
	}
	if err := s.offer(ctx, nil); err != nil {
		return err
	}
	if start {
		return s.startTimer(ctx, id(), s.uid, x.Title, x.EndsAt)
	}
	return nil
}

// accept creates both clocks from one server timestamp and the exact invitation shown.
func (s duoScope) accept(ctx context.Context, r store.DuoState) error {
	if len(r.Active) != 0 {
		return store.Conflict
	}
	f := r.Invite
	for _, user := range []string{s.uid, s.peer} {
		timer := id()
		if err := s.startTimer(ctx, timer, user, f.Title, s.now+int64(f.Minutes)*60); err != nil {
			return err
		}
		if err := exec(ctx, s.t, "INSERT INTO focus_members(timer,run,mode) VALUES(?,?,'Together')", timer, r.Key); err != nil {
			return err
		}
	}
	return s.offer(ctx, nil)
}

// credit locks a private target anonymously or commits one shared Mark with its receipt.
func (s *scope) credit(ctx context.Context, q store.DuoRequest, done *store.FocusFinish) error {
	if done == nil || done.ID != q.Key || done.Marked {
		return store.Conflict
	}
	if q.Action == store.DuoLocal {
		uid, err := uuid.Parse(q.Target)
		if err != nil || uid.String() != q.Target {
			return store.Bad
		}
		if done.Local != "" && done.Local != q.Target {
			return store.Conflict
		}
		return exec(ctx, s.t, "UPDATE focus_members SET local=? WHERE timer=?", q.Target, q.Key)
	}
	if done.Local != "" {
		return store.Conflict
	}
	ledger, err := s.loadHabits(ctx)
	if err != nil {
		return err
	}
	for _, h := range ledger.Items {
		if h.ID != q.Target {
			continue
		}
		zone, err := time.LoadLocation(h.Rule.Zone)
		if err != nil {
			return store.Bad
		}
		day := time.Unix(done.End, 0).In(zone).Format(time.DateOnly)
		cmd := store.HabitChange{Couple: s.cid, ID: q.Target, Action: "Mark", Revision: q.Revision, Date: day}
		if _, _, err = s.Habits(ctx, &cmd); err != nil {
			return err
		}
		return exec(ctx, s.t, "UPDATE focus_members SET marked=1 WHERE timer=?", q.Key)
	}
	return store.Conflict
}

// applyFocus enforces consent, personal priority and per-timer ownership.
func (s duoScope) applyFocus(ctx context.Context, q store.DuoRequest, r store.DuoState) error {
	switch q.Action {
	case store.DuoStart, store.DuoInvite:
		if q.Key != r.Key || r.Mine != "" {
			return store.Conflict
		}
		if (q.Minutes != 15 && q.Minutes != 25 && q.Minutes != 45 && q.Minutes != 60) || strings.TrimSpace(q.Title) == "" || utf8.RuneCountInString(q.Title) > 80 {
			return store.Bad
		}
		if q.Action == store.DuoStart {
			// A guarded personal timer has no shared run and never qualifies for a duo credit.
			if err := s.offer(ctx, nil); err != nil {
				return err
			}
			timer := id()
			if err := s.startTimer(ctx, timer, s.uid, q.Title, s.now+int64(q.Minutes)*60); err != nil {
				return err
			}
			return exec(ctx, s.t, "INSERT INTO focus_members(timer,run,mode) VALUES(?,'','Solo')", timer)
		}
		if len(r.Active) != 0 || r.Invite != nil {
			return store.Conflict
		}
		return s.offer(ctx, &q)
	case store.DuoAccept, store.DuoDecline, store.DuoCancel:
		if r.Invite == nil || q.Key != r.Key {
			return store.Conflict
		}
		if (r.Invite.Sender == s.uid) != (q.Action == store.DuoCancel) {
			return store.Forbidden
		}
		if q.Action == store.DuoAccept {
			return s.accept(ctx, r)
		}
		return s.offer(ctx, nil)
	case store.DuoStop, store.DuoContinue:
		if q.Key == "" || q.Key != r.Mine {
			return store.Conflict
		}
		if q.Action == store.DuoStop {
			return s.personalFocus(ctx, false, nil)
		}
		if r.Mode != store.Choice {
			return store.Conflict
		}
		return exec(ctx, s.t, "UPDATE focus_members SET mode='Solo' WHERE timer=?", q.Key)
	case store.DuoMark, store.DuoLocal:
		return s.credit(ctx, q, r.Finished)
	case store.DuoRead:
		return store.Bad
	}
	return store.Bad
}

// Focus rejects stale account projections, including read attempts during cooling.
func (s duoScope) Focus(ctx context.Context, q store.DuoRequest) (store.DuoState, error) {
	if !s.active || q.Couple != s.cid || (q.Action != store.DuoRead && !s.write) {
		return store.DuoState{}, store.Forbidden
	}
	state, err := s.focusState(ctx)
	if err != nil || q.Action == store.DuoRead {
		return state, err
	}
	if err = s.applyFocus(ctx, q, state); err != nil {
		return store.DuoState{}, err
	}
	return s.focusState(ctx)
}
