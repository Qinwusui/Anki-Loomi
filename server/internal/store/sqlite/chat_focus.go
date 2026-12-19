package sqlite

import (
	"context"
	"database/sql"
	"errors"

	"com.anki.loomi/server/internal/store"
)

// ChatFocus serializes expiry, consent, quota and projection under BEGIN IMMEDIATE.
func (d *DB) ChatFocus(ctx context.Context, uid string, q store.FocusRequest) (store.FocusView, error) {
	var view store.FocusView
	if q.Couple == "" {
		return view, store.Bad
	}
	err := d.tx(ctx, func(t *sql.Tx) error {
		pair, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		if pair.ID != q.Couple {
			return store.Forbidden
		}
		now := d.now().Unix()
		if err = exec(ctx, t, "DELETE FROM chat_pins WHERE couple=? AND at>0 AND at<=?", pair.ID, now); err != nil {
			return err
		}
		if err = applyFocus(ctx, t, q, uid, pair.PartnerID, now); err != nil {
			if errors.Is(err, store.Missing) {
				return store.Conflict
			}
			return err
		}
		view.Pins, err = list(ctx, t, `SELECT p.message,p.at,m.seq FROM chat_pins p JOIN messages m ON p.message=m.id
 WHERE p.couple=? AND m.recalled_at IS NULL ORDER BY m.seq DESC`, pair.ID)
		if err != nil {
			return err
		}
		// Keep actionable records and the recipient's inbox intact. Bound the sender's
		// completed history without deleting rows used to reject repeat invitations.
		view.Invites, err = list(ctx, t, `SELECT i.message,i.at,i.sender,i.state,m.seq FROM chat_invites i JOIN messages m ON i.message=m.id
 WHERE i.couple=?1 AND m.recalled_at IS NULL AND (
 i.state='accepted' OR (i.state='pending' AND i.at>?3)
 OR (i.sender<>?2 AND i.state IN ('pending','claimed'))
 OR i.rowid IN (SELECT rowid FROM chat_invites WHERE couple=?1 AND sender=?2 AND state<>'accepted'
   AND (state<>'pending' OR at<=?3) ORDER BY rowid DESC LIMIT 10))
 ORDER BY i.at DESC`, pair.ID, uid, now)
		if err != nil {
			return err
		}
		return t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM chat_muted WHERE couple=? AND owner=?)", pair.ID, uid).Scan(&view.Muted)
	})
	return view, err
}

// applyFocus compares the current invitation state in each transition. A claim can win only once.
func applyFocus(ctx context.Context, t *sql.Tx, q store.FocusRequest, uid, partner string, now int64) error {
	switch q.Action {
	case "":
		return nil
	case "mute":
		return exec(ctx, t, "INSERT OR IGNORE INTO chat_muted(couple,owner) VALUES(?,?)", q.Couple, uid)
	case "unmute":
		return exec(ctx, t, "DELETE FROM chat_muted WHERE couple=? AND owner=?", q.Couple, uid)
	}
	if q.Message == "" || q.At < 0 || q.At > 253402300799 {
		return store.Bad
	}
	var live bool
	if err := t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM messages WHERE couple_id=? AND id=? AND recalled_at IS NULL)", q.Couple, q.Message).Scan(&live); err != nil {
		return err
	}
	if !live {
		return store.Conflict
	}
	switch q.Action {
	case "pin":
		if q.At != 0 && q.At <= now {
			return store.Bad
		}
		return change(ctx, t, `INSERT OR IGNORE INTO chat_pins(couple,message,at) SELECT ?1,?2,?3
 WHERE (SELECT count(*) FROM chat_pins WHERE couple=?1)<3`, q.Couple, q.Message, q.At)
	case "unpin":
		return change(ctx, t, "DELETE FROM chat_pins WHERE couple=? AND message=?", q.Couple, q.Message)
	case "invite":
		return inviteOnce(ctx, t, q, uid, partner, now)
	case "accept", "decline":
		state := "declined"
		if q.Action == "accept" {
			state = "accepted"
		}
		return change(ctx, t, `UPDATE chat_invites SET state=? WHERE couple=? AND message=? AND sender<>? AND state='pending'
 AND (at>? OR ?='declined')`, state, q.Couple, q.Message, uid, now, state)
	case "cancel":
		return change(ctx, t, `UPDATE chat_invites SET state='canceled' WHERE couple=? AND message=?
 AND sender=? AND state IN ('pending','accepted')`, q.Couple, q.Message, uid)
	case "dismiss":
		return change(ctx, t, `UPDATE chat_invites SET state='canceled' WHERE couple=? AND message=? AND sender<>? AND state IN ('accepted','claimed')`, q.Couple, q.Message, uid)
	case "claim":
		return change(ctx, t, `UPDATE chat_invites SET state='claimed' WHERE couple=? AND message=? AND sender<>?
 AND state='accepted' AND at<=?`, q.Couple, q.Message, uid, now)
	}
	return store.Bad
}

// inviteOnce charges successful inserts only. Midnight is fixed UTC+8, independent of client time.
func inviteOnce(ctx context.Context, t *sql.Tx, q store.FocusRequest, uid, partner string, now int64) error {
	if q.At <= now {
		return store.Bad
	}
	var muted bool
	if err := t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM chat_muted WHERE couple=? AND owner=?)", q.Couple, partner).Scan(&muted); err != nil {
		return err
	}
	if muted {
		return store.Forbidden
	}
	if err := change(ctx, t, "INSERT OR IGNORE INTO chat_invites(couple,message,sender,at,state) VALUES(?,?,?,?,'pending')", q.Couple, q.Message, uid, q.At); err != nil {
		return err
	}
	day := (now + 8*3600) / 86400
	err := change(ctx, t, `INSERT INTO chat_quota(sender,day,used) VALUES(?,?,1) ON CONFLICT(sender) DO UPDATE SET
 day=excluded.day,used=CASE WHEN day=excluded.day THEN used+1 ELSE 1 END
 WHERE day<>excluded.day OR used<10`, uid, day)
	if errors.Is(err, store.Missing) {
		return store.ErrFocusLimit
	}
	return err
}
