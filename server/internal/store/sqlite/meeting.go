package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// Meeting reads both decisions under the pair transaction. Revocation wins within its original consent round.
func (s *scope) Meeting(ctx context.Context, q store.MeetingRequest) (store.MeetingState, error) {
	var r store.MeetingState
	var active bool
	if err := s.t.QueryRowContext(ctx, "SELECT status='active' FROM couples WHERE id=?", s.cid).Scan(&active); err != nil {
		return r, fmt.Errorf("check meeting: %w", err)
	}
	if !active {
		return r, store.Cooling
	}
	if q.Action != "" {
		if !s.write {
			return r, store.Forbidden
		}
		if q.UserID != s.uid || q.CoupleID != s.cid {
			return r, store.Conflict
		}
		if q.Action == "disable" {
			// The second consent or a place edit can race withdrawal. An earlier round cannot erase a later one.
			var matching bool
			if err := s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM meetings m JOIN trend.consents c
            ON c.couple=m.couple AND m.generation=c.generation WHERE c.couple=? AND c.round=? AND (c.started>0 OR c.initiator=?))`, s.cid, q.Round, s.uid).Scan(&matching); err != nil {
				return r, fmt.Errorf("check trend round: %w", err)
			}
			if !matching {
				return r, store.Conflict
			}
			if err := stopTrend(ctx, s.t, s.cid); err != nil {
				return r, err
			}
		} else if err := s.changeMeeting(ctx, q); err != nil {
			return r, err
		}
	}
	r.CoupleID, r.UserID = s.cid, s.uid
	var secret []byte
	var generation, initiator string
	err := s.t.QueryRowContext(ctx, `SELECT m.version,m.place,m.proposer=?,m.confirmed,coalesce(c.generation,''),coalesce(c.initiator,''),coalesce(c.started,0)>0,coalesce(c.round,'')
 FROM meetings m LEFT JOIN trend.consents c ON c.couple=m.couple AND c.generation=m.generation WHERE m.couple=?`, s.uid, s.cid).
		Scan(&r.Version, &secret, &r.Mine, &r.Confirmed, &generation, &initiator, &r.Trend, &r.Round)
	if errors.Is(err, sql.ErrNoRows) {
		return r, nil
	}
	if err != nil {
		return r, fmt.Errorf("read meeting: %w", err)
	}
	if len(secret) > 0 {
		raw, e := crypto.Open(s.db.key, "meeting:"+s.cid, secret)
		if e != nil {
			return r, fmt.Errorf("open place: %w", e)
		}
		if e = json.Unmarshal(raw, &r.Place); e != nil {
			return r, fmt.Errorf("decode place: %w", e)
		}
	}
	r.TrendMine = r.Trend || initiator == s.uid
	r.TrendPeer = r.Trend || initiator != "" && initiator != s.uid
	if r.Trend {
		r.Samples, err = s.samples(ctx, generation)
	}
	return r, err
}

// changeMeeting compares the exact preview generation, including after a cooling cancellation.
func (s *scope) changeMeeting(ctx context.Context, q store.MeetingRequest) error {
	if err := exec(ctx, s.t, "INSERT OR IGNORE INTO meetings(couple,version) VALUES(?,'')", s.cid); err != nil {
		return fmt.Errorf("init meeting: %w", err)
	}
	var version string
	if err := s.t.QueryRowContext(ctx, "SELECT version FROM meetings WHERE couple=?", s.cid).Scan(&version); err != nil {
		return fmt.Errorf("meeting version: %w", err)
	}
	if version != q.Version {
		return store.Conflict
	}
	switch q.Action {
	case "propose":
		p := q.Place
		if p == nil || p.Latitude == nil || p.Longitude == nil || math.Abs(*p.Latitude) > 90 || math.Abs(*p.Longitude) > 180 || p.Radius < 50 || p.Radius > 1000 || strings.TrimSpace(p.Name) == "" || utf8.RuneCountInString(p.Name) > 60 {
			return store.Bad
		}
		raw, err := json.Marshal(p)
		if err != nil {
			return store.Bad
		}
		secret, err := crypto.Seal(s.db.key, "meeting:"+s.cid, raw)
		if err != nil {
			return fmt.Errorf("protect place: %w", err)
		}
		return exec(ctx, s.t, "UPDATE meetings SET place=?,proposer=?,confirmed=0,version=? WHERE couple=?", secret, s.uid, id(), s.cid)
	case "confirm":
		err := change(ctx, s.t, "UPDATE meetings SET confirmed=1,version=? WHERE couple=? AND place IS NOT NULL AND proposer<>? AND confirmed=0", id(), s.cid, s.uid)
		if errors.Is(err, store.Missing) {
			return store.Conflict
		}
		return err
	case "remove":
		return exec(ctx, s.t, "UPDATE meetings SET place=NULL,proposer='',confirmed=0,version=? WHERE couple=?", id(), s.cid)
	case "enable":
		return s.enableTrend(ctx)
	default:
		return store.Bad
	}
}
