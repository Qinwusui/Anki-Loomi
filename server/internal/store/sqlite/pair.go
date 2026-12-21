package sqlite

import (
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"errors"
)

type scope struct {
	db       *DB
	t        *sql.Tx
	uid, cid string
	now      int64
	write    bool
}

// Expire removes expired AI recovery records and old coordinates on the maintenance tick. Reads independently enforce the TTL.
func (d *DB) Expire(ctx context.Context) error {
	return d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		if err := exec(ctx, t, expireSQL, now); err != nil {
			return err
		}
		if err := exec(ctx, t, "DELETE FROM ai_cancellations WHERE expires<=?", now); err != nil {
			return err
		}
		if err := exec(ctx, t, "DELETE FROM ai_requests WHERE expires<=?", now); err != nil {
			return err
		}
		if err := exec(ctx, t, "UPDATE pair_moments SET body=NULL,expires=0 WHERE body IS NOT NULL AND expires<=?", now); err != nil {
			return err
		}
		if err := exec(ctx, t, "UPDATE pair_moments SET ticket=NULL WHERE ticket IS NOT NULL AND last_pat<=?", now-patTTL); err != nil {
			return err
		}
		if err := expireTrend(ctx, t, now); err != nil {
			return err
		}
		// Inactive users may never reopen the bot. Expire encrypted drafts and replay records too.
		if err := exec(ctx, t, "DELETE FROM bot_commands WHERE created<=?", now-taskTTL); err != nil {
			return err
		}
		return exec(ctx, t, "UPDATE partner_presence SET "+clearLocation+" WHERE sampled_at>0 AND sampled_at<=?", now-locationTTL)
	})
}

const expireSQL = "UPDATE couples SET status='archived' WHERE status='cooling_off' AND cooling_until<=?"

func lookup(ctx context.Context, t *sql.Tx, uid string, now int64) (store.Pair, error) {
	var p store.Pair
	if e := exec(ctx, t, expireSQL, now); e != nil {
		return p, e
	}
	e := t.QueryRowContext(ctx, `SELECT c.id,c.user_a_id,coalesce(c.user_b_id,''),c.status,coalesce(c.invite_code,''),c.love_start_date,coalesce(c.next_meeting_date,''),coalesce(c.next_meeting_note,''),coalesce(c.space_cover_media_id,''),coalesce(c.space_bio,''),coalesce(u.id,''),coalesce(u.nickname,''),coalesce(u.avatar_url,''),coalesce(c.cooling_until,0),c.created_at
FROM couples c
LEFT JOIN users u ON u.id = CASE WHEN c.user_a_id=? THEN c.user_b_id ELSE c.user_a_id END
WHERE c.status!='archived' AND (c.user_a_id=? OR c.user_b_id=?)`, uid, uid, uid).Scan(
		&p.ID, &p.A, &p.B, &p.Status, &p.InviteCode, &p.LoveStartDate, &p.NextMeetingDate, &p.NextMeetingNote, &p.SpaceCoverMediaID, &p.SpaceBio, &p.PartnerID, &p.PartnerNickname, &p.PartnerAvatarURL, &p.CoolingUntil, &p.CreatedAt)
	return p, e
}

// UpdateMeta updates love_start_date, next_meeting_date, and next_meeting_note for an active couple.
func (d *DB) UpdateMeta(ctx context.Context, uid, loveStartDate, nextMeetingDate, nextMeetingNote string) (store.Pair, error) {
	var result store.Pair
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, e := lookup(ctx, t, uid, now)
		if e != nil {
			return e
		}
		if p.Status == "cooling_off" {
			return store.Cooling
		}
		if p.Status != "active" {
			return store.Forbidden
		}
		if e = change(ctx, t, "UPDATE couples SET love_start_date=?,next_meeting_date=?,next_meeting_note=? WHERE id=?", loveStartDate, nextMeetingDate, nextMeetingNote, p.ID); e != nil {
			return e
		}
		result, e = lookup(ctx, t, uid, now)
		return e
	})
	return result, err
}

// UpdateSpace updates space_cover_media_id and space_bio for an active couple.
func (d *DB) UpdateSpace(ctx context.Context, uid, coverMediaID, bio string) (store.Pair, error) {
	var result store.Pair
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, e := lookup(ctx, t, uid, now)
		if e != nil {
			return e
		}
		if p.Status == "cooling_off" {
			return store.Cooling
		}
		if p.Status != "active" {
			return store.Forbidden
		}
		if coverMediaID != "" {
			var exists int
			if err := t.QueryRowContext(ctx, "SELECT 1 FROM media_assets WHERE id=? AND couple_id=?"+legacyMediaOnly, coverMediaID, p.ID).Scan(&exists); err != nil {
				return store.Missing
			}
		}
		if e = change(ctx, t, "UPDATE couples SET space_cover_media_id=?,space_bio=? WHERE id=?", coverMediaID, bio, p.ID); e != nil {
			return e
		}
		result, e = lookup(ctx, t, uid, now)
		return e
	})
	return result, err
}

// Pair serializes invite/join and unbind transitions for both participants.
func (d *DB) Pair(ctx context.Context, uid, action, arg string) (store.Pair, error) {
	var result store.Pair
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, e := lookup(ctx, t, uid, now)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		switch action {
		case "get":
			if errors.Is(e, sql.ErrNoRows) {
				return nil
			}
		case "invite":
			if p.ID != "" && p.Status != "pending" {
				return store.Conflict
			}
			if p.ID == "" {
				e = exec(ctx, t, "INSERT INTO couples(id,user_a_id,invite_code,love_start_date,status,created_at) VALUES(?,?,?,?,'pending',?)", id(), uid, crypto.Opaque()[:12], arg, now)
			}
		case "join":
			// If both partners invited each other, retire this user's pending invitation atomically.
			if p.Status == "pending" {
				if err := exec(ctx, t, "UPDATE couples SET status='archived',invite_code=NULL WHERE id=?", p.ID); err != nil {
					return err
				}
			} else if p.ID != "" {
				return store.Conflict
			}
			e = change(ctx, t, "UPDATE couples SET user_b_id=?,status='active',invite_code=NULL WHERE invite_code=? AND status='pending' AND user_a_id<>?", uid, arg, uid)
		case "unbind":
			if p.Status != "active" {
				return store.Conflict
			}
			e = change(ctx, t, "UPDATE couples SET status='cooling_off',cooling_until=? WHERE id=?", now+86400, p.ID)
			// Invalidate even a pending first opt-in from either device before cancellation can reactivate the pair.
			if e == nil {
				if err := stopTrend(ctx, t, p.ID); err != nil {
					return err
				}
				if err := exec(ctx, t, "UPDATE meetings SET place=NULL,proposer='',confirmed=0 WHERE couple=?", p.ID); err != nil {
					return err
				}
				if err := revokeCycles(ctx, t, p); err != nil {
					return err
				}
				for _, member := range []string{p.A, p.B} {
					if err := resetShare(ctx, t, p.ID, member, store.LocationOff, now); err != nil {
						return err
					}
				}
			}
		case "cancel":
			if p.Status != "cooling_off" {
				return store.Conflict
			}
			e = change(ctx, t, "UPDATE couples SET status='active',cooling_until=NULL WHERE id=?", p.ID)
		default:
			return store.Bad
		}
		if e != nil {
			return e
		}
		result, e = lookup(ctx, t, uid, now)
		return e
	})
	if err == nil && result.ID == "" {
		return result, store.Missing
	}
	return result, err
}

// Within grants a transaction-scoped capability only to current members.
func (d *DB) Within(ctx context.Context, uid string, write bool, fn func(store.Group) error) error {
	var denied error
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, e := lookup(ctx, t, uid, now)
		if errors.Is(e, sql.ErrNoRows) || p.Status == "pending" {
			denied = store.Forbidden
			return nil
		}
		if e != nil {
			return e
		}
		if p.Status == "cooling_off" && write {
			return store.Cooling
		}
		s := &scope{d, t, uid, p.ID, now, write}
		return fn(store.Group{Drafts: s, Lines: lineScope{s, p.PartnerID, p.Status == "active"}, Quizzes: quizScope{s, p.PartnerID, p.Status == "active"}, Memories: memoryScope{s, p.PartnerID, p.Status == "active"}, Duo: duoScope{s, p.PartnerID, p.Status == "active"}, Moments: momentScope{s, p.PartnerID, p.Status == "active"}, Boards: boardScope{s, p.PartnerID, p.Status == "active"}, Desk: s, Scheduled: s, Habits: s, Chores: s, Todos: s, Calendar: s, Pair: p, Chat: s, Attachments: s, Social: s, Finance: s, Location: s})
	})
	if err != nil {
		return err
	}
	return denied
}
