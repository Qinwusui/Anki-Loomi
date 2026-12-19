package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// Seconds on the server clock. The rate limit survives reconnects and preference changes.
const (
	patTTL      = 5
	patCooldown = 15
)

// momentScope pins author and recipient to the same membership snapshot, including read-only calls.
type momentScope struct {
	*scope
	partner string
	active  bool
}

// ApplyMoment confines each write to the caller except pat tickets, which belong to the receiver.
func (s momentScope) ApplyMoment(ctx context.Context, q store.MomentRequest) (store.MomentResult, error) {
	out := store.MomentResult{Couple: s.cid, Now: s.now, Receiving: true}
	partner := s.partner
	if !s.active || q.Couple != s.cid || partner == "" || partner == s.uid || (!s.write && q.Action != store.MomentGet) {
		return out, store.Forbidden
	}
	var err error
	switch q.Action {
	case store.MomentGet:
	case store.MomentShare:
		err = s.shareMoment(ctx, q)
	case store.MomentClear:
		err = exec(ctx, s.t, "UPDATE pair_moments SET body=NULL,expires=0 WHERE couple=? AND member=?", s.cid, s.uid)
	case store.MomentReceive:
		if q.Enabled == nil {
			return out, store.Bad
		}
		err = exec(ctx, s.t, `INSERT INTO pair_moments(couple,member,receiving) VALUES(?,?,?)
    ON CONFLICT(couple,member) DO UPDATE SET receiving=excluded.receiving,ticket=CASE WHEN excluded.receiving THEN ticket END`, s.cid, s.uid, *q.Enabled)
		// Switching reception never reads or decrypts either status, even on the write path.
		out.Receiving = *q.Enabled
		return out, err
	case store.MomentPat:
		err = s.issuePat(ctx, partner, &out)
		return out, err
	case store.MomentClaim:
		if q.Ticket == "" {
			return out, store.Bad
		}
		// Return the original deadline so a delayed HTTP response cannot cause a late vibration.
		var last int64
		err = s.t.QueryRowContext(ctx, `UPDATE pair_moments SET ticket=NULL
            WHERE couple=? AND member=? AND receiving=1 AND ticket=? AND last_pat>? AND last_pat<=?
            RETURNING last_pat`, s.cid, s.uid, q.Ticket, s.now-patTTL, s.now).Scan(&last)
		if errors.Is(err, sql.ErrNoRows) {
			out.Pat = store.PatUnavailable
			return out, nil
		}
		if err != nil {
			return out, err
		}
		out.Pat = store.PatAccepted
		out.PatExpires = last + patTTL
		return out, nil
	default:
		return out, store.Bad
	}
	if err != nil {
		return out, err
	}
	err = s.readMoments(ctx, partner, &out)
	return out, err
}

// issuePat atomically reserves one slot, shared across all sender devices.
func (s *scope) issuePat(ctx context.Context, partner string, out *store.MomentResult) error {
	if err := exec(ctx, s.t, "INSERT OR IGNORE INTO pair_moments(couple,member) VALUES(?,?)", s.cid, partner); err != nil {
		return err
	}
	var receiving bool
	var last int64
	if err := s.t.QueryRowContext(ctx, "SELECT receiving,last_pat FROM pair_moments WHERE couple=? AND member=?", s.cid, partner).Scan(&receiving, &last); err != nil {
		return err
	}
	if !receiving {
		out.Pat = store.PatUnavailable
		return nil
	}
	if last != 0 && s.now-last < patCooldown {
		out.Pat = store.PatLimited
		return nil
	}
	out.Ticket = crypto.Opaque()
	out.Pat = store.PatSubmitted
	return exec(ctx, s.t, "UPDATE pair_moments SET ticket=?,last_pat=? WHERE couple=? AND member=?", out.Ticket, s.now, s.cid, partner)
}

// validMomentBody applies the same content limits to new and previously encrypted statuses.
func validMomentBody(mood, company string) bool {
	return (strings.TrimSpace(mood) != "" || strings.TrimSpace(company) != "") &&
		utf8.RuneCountInString(mood) <= 32 && utf8.RuneCountInString(company) <= 60
}

// shareMoment uses the pair and author as authenticated context for the encrypted body.
func (s *scope) shareMoment(ctx context.Context, q store.MomentRequest) error {
	if q.Hours == 0 {
		q.Hours = 4
	}
	mood, company := strings.TrimSpace(q.Mood), strings.TrimSpace(q.Company)
	if !validMomentBody(mood, company) || (q.Hours != 1 && q.Hours != 4 && q.Hours != 12 && q.Hours != 24) {
		return store.Bad
	}
	expires := s.now + int64(q.Hours)*3600
	raw, err := json.Marshal(store.Moment{Mood: mood, Company: company, Expires: expires})
	if err != nil {
		return err
	}
	body, err := crypto.Seal(s.db.key, "moment:"+s.cid+":"+s.uid, raw)
	if err != nil {
		return err
	}
	return exec(ctx, s.t, `INSERT INTO pair_moments(couple,member,body,expires) VALUES(?,?,?,?)
 ON CONFLICT(couple,member) DO UPDATE SET body=excluded.body,expires=excluded.expires`, s.cid, s.uid, body, expires)
}

// readMoments never returns expired text or a partner's reception preference.
func (s *scope) readMoments(ctx context.Context, partner string, out *store.MomentResult) (err error) {
	rows, err := s.t.QueryContext(ctx, `SELECT member,receiving,body,CASE WHEN typeof(expires)='integer' THEN expires ELSE 0 END
        FROM pair_moments WHERE couple=? AND member IN (?,?)`, s.cid, s.uid, partner)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var member string
		var receiving bool
		var body []byte
		var expires int64
		if e := rows.Scan(&member, &receiving, &body, &expires); e != nil {
			return e
		}
		if member == s.uid {
			out.Receiving = receiving
		}
		if expires <= s.now || body == nil {
			continue
		}
		// Only a bad payload is omitted. Query, scan and close failures still propagate.
		raw, e := crypto.Open(s.db.key, "moment:"+s.cid+":"+member, body)
		if e != nil || !utf8.Valid(raw) {
			continue
		}
		var m store.Moment
		if json.Unmarshal(raw, &m) != nil || m.Expires != expires || !validMomentBody(m.Mood, m.Company) {
			continue
		}
		if member == s.uid {
			out.Mine = &m
		} else {
			out.Partner = &m
		}
	}
	return rows.Err()
}
