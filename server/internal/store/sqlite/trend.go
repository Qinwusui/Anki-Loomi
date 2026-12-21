package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"strconv"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// enableTrend accepts only the other account's matching offer. Rotation fences a torn multi-file commit.
func (s *scope) enableTrend(ctx context.Context) error {
	var precise bool
	if err := s.t.QueryRowContext(ctx, "SELECT count(*)=2 FROM partner_presence WHERE couple_id=? AND location_mode='precise'", s.cid).Scan(&precise); err != nil {
		return fmt.Errorf("read sharing: %w", err)
	}
	if !precise {
		return store.Conflict
	}
	var initiator, round string
	var started int64
	err := s.t.QueryRowContext(ctx, `SELECT c.initiator,c.started,c.round FROM meetings m JOIN trend.consents c
 ON m.couple=c.couple AND m.generation=c.generation WHERE m.couple=?`, s.cid).Scan(&initiator, &started, &round)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		initiator, round = s.uid, id()
	case err != nil:
		return fmt.Errorf("read consent: %w", err)
	case started > 0 || initiator == s.uid:
		return store.Conflict
	default:
		// A previously accepted device timestamp can lead the server by maxClockSkew.
		// Both future fixes must pass the upper bound captured in this consent transaction.
		if err = s.t.QueryRowContext(ctx, `SELECT max(?,coalesce(max(sampled_at),0))
           FROM partner_presence WHERE couple_id=?`, s.now, s.cid).Scan(&started); err != nil {
			return fmt.Errorf("fence pre-consent samples: %w", err)
		}
	}
	generation := id()
	if err = exec(ctx, s.t, "DELETE FROM trend.consents WHERE couple=?", s.cid); err != nil {
		return fmt.Errorf("rotate consent: %w", err)
	}
	if err = exec(ctx, s.t, "INSERT INTO trend.consents VALUES(?,?,?,?,?)", s.cid, generation, initiator, started, round); err != nil {
		return fmt.Errorf("save consent: %w", err)
	}
	return exec(ctx, s.t, "UPDATE meetings SET generation=?,version=? WHERE couple=?", generation, id(), s.cid)
}

// stopTrend also fences delayed first opt-ins when no proposal exists yet.
func stopTrend(ctx context.Context, t *sql.Tx, cid string) error {
	if err := exec(ctx, t, "DELETE FROM trend.consents WHERE couple=?", cid); err != nil {
		return fmt.Errorf("stop recording: %w", err)
	}
	return exec(ctx, t, `INSERT INTO meetings(couple,version) VALUES(?,?) ON CONFLICT(couple)
 DO UPDATE SET generation='',version=excluded.version`, cid, id())
}

// recordDistance runs only on a newly accepted precise fix. Never backfill from pre-consent samples.
func (s *scope) recordDistance(ctx context.Context) error {
	var generation string
	var a, b, c, d float64
	err := s.t.QueryRowContext(ctx, `SELECT x.generation,a.latitude,a.longitude,b.latitude,b.longitude
 FROM meetings m JOIN trend.consents x ON m.couple=x.couple AND x.generation=m.generation
 JOIN partner_presence a ON a.couple_id=m.couple AND a.user_id=?1
 JOIN partner_presence b ON b.couple_id=m.couple AND b.user_id<>?1
 WHERE m.couple=?2 AND x.started>0 AND a.location_mode='precise' AND b.location_mode='precise'
 AND min(a.sampled_at,b.sampled_at)>max(x.started,?3-120) AND max(a.sampled_at,b.sampled_at)<=?3
 AND min(a.location_accuracy,b.location_accuracy)>0 AND max(a.location_accuracy,b.location_accuracy)<=100
 AND NOT EXISTS(SELECT 1 FROM trend.samples WHERE generation=x.generation AND at>?3-3600)`, s.uid, s.cid, s.now).Scan(&generation, &a, &b, &c, &d)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("check distance: %w", err)
	}
	const rad = math.Pi / 180
	lat, lon := math.Sin((a-c)*rad/2), math.Sin((b-d)*rad/2)
	h := lat*lat + math.Cos(a*rad)*math.Cos(c*rad)*lon*lon
	meters := int(math.Round(2*6371000*math.Asin(math.Sqrt(min(1, h)))/100)) * 100
	value, err := crypto.Seal(s.db.key, distanceKey(generation, s.now), []byte(strconv.Itoa(meters)))
	if err != nil {
		return fmt.Errorf("protect distance: %w", err)
	}
	return exec(ctx, s.t, "INSERT INTO trend.samples VALUES(?,?,?)", generation, s.now, value)
}

// distanceKey binds encrypted distances to their consent generation and timestamp.
func distanceKey(generation string, at int64) string {
	return fmt.Sprintf("trend:%s:%d", generation, at)
}

// samples filters the exact seven-day boundary even between maintenance ticks.
func (s *scope) samples(ctx context.Context, generation string) (result []store.DistanceSample, resultErr error) {
	rows, err := s.t.QueryContext(ctx, "SELECT at,distance FROM trend.samples WHERE generation=? AND at>? AND at<=? ORDER BY at", generation, s.now-trendTTL, s.now)
	if err != nil {
		return nil, fmt.Errorf("read samples: %w", err)
	}
	defer func() { resultErr = errors.Join(resultErr, rows.Close()) }()
	for rows.Next() {
		var sample store.DistanceSample
		var data []byte
		if err = rows.Scan(&sample.At, &data); err != nil {
			return nil, fmt.Errorf("read distance: %w", err)
		}
		raw, e := crypto.Open(s.db.key, distanceKey(generation, sample.At), data)
		if e != nil {
			return nil, fmt.Errorf("open distance: %w", e)
		}
		sample.Meters, e = strconv.Atoi(string(raw))
		if e != nil {
			return nil, errors.New("invalid distance")
		}
		result = append(result, sample)
	}
	return result, rows.Err()
}
