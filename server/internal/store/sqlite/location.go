package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"math"

	"com.anki.loomi/server/internal/store"
)

const (
	locationTTL   = 900 // Seconds after sampling, independent of unrelated status updates.
	maxSampleAge  = 120
	maxClockSkew  = 30
	clearLocation = `latitude=NULL,longitude=NULL,location_accuracy=0,city='',fuzzy_distance_only=1,
		weather_summary='',temp_c=0,geofence_label='',sampled_at=0`
)

// resetShare creates a revision even for a first revocation, fencing queued opt-ins on other devices.
func resetShare(ctx context.Context, t *sql.Tx, cid, uid string, mode store.LocationMode, now int64) error {
	return exec(ctx, t, `INSERT INTO partner_presence(couple_id,user_id,location_mode,location_revision,updated_at)
		VALUES(?,?,?,1,?) ON CONFLICT(couple_id,user_id) DO UPDATE SET
		location_mode=excluded.location_mode,location_revision=location_revision+1,updated_at=excluded.updated_at,`+
		clearLocation, cid, uid, mode, now)
}

// ChangeLocationShare serializes consent with pair changes. Revocation remains possible during cooling.
func (d *DB) ChangeLocationShare(ctx context.Context, uid string, in store.LocationShare) (store.Pair, store.LocationShare, error) {
	var pair store.Pair
	var state store.LocationShare
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, err := lookup(ctx, t, uid, now)
		if errors.Is(err, sql.ErrNoRows) || p.Status == "pending" {
			return store.Forbidden
		}
		if err != nil {
			return err
		}
		if p.ID != in.CoupleID {
			return store.Conflict
		}
		s := scope{t: t, cid: p.ID, uid: uid, now: now}
		switch in.Mode {
		case store.LocationOff:
			// Off always wins regardless of the cached revision.
		case store.LocationCity, store.LocationPrecise:
			if p.Status != "active" {
				return store.Cooling
			}
			cur, err := s.LocationShare(ctx)
			if err != nil {
				return err
			}
			if in.Revision != cur.Revision {
				return store.Conflict
			}
		default:
			return store.Bad
		}
		// Renewing precise permission resets the fix, but must not erase an independent consent round.
		if in.Mode != store.LocationPrecise {
			if err := stopTrend(ctx, t, p.ID); err != nil {
				return err
			}
		}
		if err := resetShare(ctx, t, p.ID, uid, in.Mode, now); err != nil {
			return err
		}
		pair = p
		state, err = s.LocationShare(ctx)
		return err
	})
	return pair, state, err
}

// LocationShare defaults to off for a new pair even if the member shared with a previous partner.
func (s *scope) LocationShare(ctx context.Context) (store.LocationShare, error) {
	state := store.LocationShare{CoupleID: s.cid, Mode: store.LocationOff}
	err := s.t.QueryRowContext(ctx, `SELECT location_mode,location_revision FROM partner_presence
		WHERE couple_id=? AND user_id=?`, s.cid, s.uid).Scan(&state.Mode, &state.Revision)
	if errors.Is(err, sql.ErrNoRows) {
		return state, nil
	}
	return state, err
}

// CheckFix validates the pair, account, revision and timestamp before coordinates leave the API.
func (s *scope) CheckFix(ctx context.Context, f store.LocationFix) error {
	if !s.write {
		return store.Forbidden
	}
	if f.CoupleID != s.cid {
		return store.Conflict
	}
	if f.Latitude == nil || f.Longitude == nil || math.Abs(*f.Latitude) > 90 || math.Abs(*f.Longitude) > 180 ||
		f.Accuracy < 0 || f.Accuracy > 1_000_000 || len(f.Geofence) > 256 || len(f.Weather) > 256 {
		return store.Bad
	}
	if f.SampledAt < s.now-maxSampleAge || f.SampledAt > s.now+maxClockSkew {
		return store.Conflict
	}
	var mode store.LocationMode
	var revision, previous int64
	err := s.t.QueryRowContext(ctx, `SELECT location_mode,location_revision,sampled_at FROM partner_presence
		WHERE couple_id=? AND user_id=?`, s.cid, s.uid).Scan(&mode, &revision, &previous)
	if errors.Is(err, sql.ErrNoRows) {
		return store.Conflict
	}
	if err != nil {
		return err
	}
	if revision != f.Revision || f.SampledAt <= previous {
		return store.Conflict
	}
	switch mode {
	case store.LocationCity:
		// City clients must round before upload. Never forward an exact sample to a provider.
		for _, v := range []float64{*f.Latitude, *f.Longitude} {
			if v != math.Round(v*10)/10 {
				return store.Bad
			}
		}
	case store.LocationPrecise:
	case store.LocationOff:
		return store.Conflict
	}
	return nil
}

// SaveFix rechecks consent after external I/O and keeps all coarse coordinates out of storage.
func (s *scope) SaveFix(ctx context.Context, f store.LocationFix, city string) (store.Row, error) {
	if err := s.CheckFix(ctx, f); err != nil {
		return nil, err
	}
	err := change(ctx, s.t, `UPDATE partner_presence SET
		latitude=CASE WHEN location_mode='precise' THEN ? END,
		longitude=CASE WHEN location_mode='precise' THEN ? END,
		location_accuracy=CASE WHEN location_mode='precise' THEN ? ELSE 0 END,
		geofence_label=CASE WHEN location_mode='precise' THEN ? ELSE '' END,
		fuzzy_distance_only=location_mode!='precise',city=?,weather_summary=?,temp_c=?,sampled_at=?,updated_at=?
		WHERE couple_id=? AND user_id=? AND location_revision=?`,
		*f.Latitude, *f.Longitude, f.Accuracy, f.Geofence, city, f.Weather, f.TempC, f.SampledAt, s.now, s.cid, s.uid, f.Revision)
	if err != nil {
		return nil, err
	}
	if err := s.recordDistance(ctx); err != nil {
		return nil, err
	}
	return s.OwnPresence(ctx)
}

// readPresence applies the same field-level projection for REST and queued socket events.
// A stale fix retains its sample time for display until expiry. Status writes never extend it.
func (s *scope) readPresence(ctx context.Context, own bool) (store.Row, error) {
	const q = `WITH current AS (
		SELECT p.*,c.status='active' AND p.location_mode!='off' AND p.sampled_at>? AS visible
		FROM partner_presence p JOIN couples c ON c.id=p.couple_id
		WHERE p.couple_id=? AND (p.user_id=?)=?
	)
	SELECT user_id,couple_id,location_mode,location_revision,
		CASE WHEN visible THEN sampled_at ELSE 0 END AS sampled_at,
		CASE WHEN visible AND location_mode='precise' THEN latitude END AS latitude,
		CASE WHEN visible AND location_mode='precise' THEN longitude END AS longitude,
		CASE WHEN visible AND location_mode='precise' THEN location_accuracy ELSE 0 END AS location_accuracy,
		CASE WHEN visible AND location_mode='precise' THEN coalesce(geofence_label,'') ELSE '' END AS geofence_label,
		CASE WHEN visible THEN coalesce(city,'') ELSE '' END AS city,
		CASE WHEN visible THEN coalesce(weather_summary,'') ELSE '' END AS weather_summary,
		CASE WHEN visible THEN coalesce(temp_c,0) ELSE 0 END AS temp_c,
		NOT (visible AND location_mode='precise') AS fuzzy_distance_only,
		coalesce(battery_pct,0) AS battery_pct,coalesce(is_charging,0) AS is_charging,
		coalesce(dnd_enabled,0) AS dnd_enabled,coalesce(goodnight_at,0) AS goodnight_at,
		coalesce(updated_at,0) AS updated_at FROM current`
	return one(list(ctx, s.t, q, s.now-locationTTL, s.cid, s.uid, own))
}
