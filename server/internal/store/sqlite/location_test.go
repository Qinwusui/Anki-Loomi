package sqlite

import (
	"database/sql"
	"errors"
	"path/filepath"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
)

// TestLocationMigration exercises a real v6 file with disclosable legacy data, including a NULL status.
func TestLocationMigration(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "upgrade.db")
	old, err := sql.Open("sqlite", path)
	must(t, err)
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006} {
		_, err = old.ExecContext(ctx, migration)
		must(t, err)
	}
	_, err = old.ExecContext(ctx, `INSERT INTO users(id,email,password_hash,created_at) VALUES('a','a','',0),('b','b','',0);
		INSERT INTO couples(id,user_a_id,user_b_id,status,created_at) VALUES ('ab','a','b','active',0);
		INSERT INTO partner_presence(user_id,couple_id,latitude,longitude,location_accuracy,city,geofence_label,weather_summary,temp_c,battery_pct)
		VALUES('a','ab',23,120,17,'legacy','home','rain',21,70)`)
	must(t, err)
	must(t, old.Close())
	d, err := Open(ctx, path, config.Config{})
	must(t, err)
	t.Cleanup(func() { must(t, d.Close()) })
	assertPurged(t, d, "a")
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		p, err := g.Social.Presence(ctx, nil)
		if err != nil {
			return err
		}
		if p["battery_pct"] != int64(70) || p["location_mode"] != "off" || p["location_revision"] != int64(0) {
			t.Fatal("migration changed unrelated status or enabled consent")
		}
		for key, value := range p {
			if key != "latitude" && key != "longitude" && value == nil {
				t.Fatalf("nullable %s in migrated presence", key)
			}
		}
		return nil
	}))
}

// assertPurged checks actual stored values independently of the public redaction query.
func assertPurged(t *testing.T, d *DB, uid string) {
	t.Helper()
	var n int
	must(t, d.db.QueryRowContext(t.Context(), `SELECT count(*) FROM partner_presence WHERE user_id=? AND
		latitude IS NULL AND longitude IS NULL AND location_accuracy=0 AND city='' AND sampled_at=0 AND
		weather_summary='' AND temp_c=0 AND geofence_label=''`, uid).Scan(&n))
	if n != 1 {
		t.Fatal("sensitive data not purged from storage")
	}
}

// TestLocationLifetime separates sample freshness from ongoing battery reports and real consent changes.
func TestLocationLifetime(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	now := time.Unix(1800000000, 0)
	d.now = func() time.Time { return now }
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	in := store.LocationShare{CoupleID: pair.ID, Mode: store.LocationPrecise}
	_, state, err := d.ChangeLocationShare(ctx, "a", in)
	must(t, err)
	lat, lon := 23.22, 120.12
	f := store.LocationFix{CoupleID: pair.ID, Revision: state.Revision, SampledAt: now.Unix(), Latitude: &lat, Longitude: &lon, Accuracy: 10, Geofence: "home", Weather: "rain", TempC: 18}
	save := func() error {
		return d.Within(ctx, "a", true, func(g store.Group) error {
			_, err := g.Location.SaveFix(ctx, f, "city")
			return err
		})
	}
	must(t, save())
	if !errors.Is(save(), store.Conflict) {
		t.Fatal("accepted replay")
	}
	f.SampledAt--
	if !errors.Is(save(), store.Conflict) {
		t.Fatal("accepted older sample")
	}
	now = now.Add(899 * time.Second)
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		row, err := g.Social.Presence(ctx, &store.Presence{BatteryPct: 55, FuzzyDistanceOnly: true})
		if err != nil {
			return err
		}
		if row["sampled_at"] != f.SampledAt+1 || row["latitude"] != lat {
			t.Fatal("status refreshed or cleared stale fix")
		}
		return nil
	}))
	now = now.Add(time.Second)
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		row, err := g.Social.Presence(ctx, nil)
		if err != nil {
			return err
		}
		if row["sampled_at"] != int64(0) || row["latitude"] != nil || row["city"] != "" || row["weather_summary"] != "" || row["geofence_label"] != "" || row["battery_pct"] != int64(55) {
			t.Fatal("expiry incorrectly depended on sweep or status update")
		}
		return nil
	}))
	must(t, d.Expire(ctx))
	assertPurged(t, d, "a")
	f.SampledAt = now.Unix()
	must(t, save())
	_, err = d.Pair(ctx, "b", "unbind", "")
	must(t, err)
	assertPurged(t, d, "a")
	in.Revision = state.Revision
	if _, _, err = d.ChangeLocationShare(ctx, "a", in); !errors.Is(err, store.Cooling) {
		t.Fatal("enabled in cooling")
	}
	_, err = d.Pair(ctx, "b", "cancel", "")
	must(t, err)
	if !errors.Is(save(), store.Conflict) {
		t.Fatal("cancellation restored prior consent")
	}
	if _, _, err = d.ChangeLocationShare(ctx, "a", in); !errors.Is(err, store.Conflict) {
		t.Fatal("accepted pending opt-in after cooling")
	}
	_, err = d.Pair(ctx, "a", "unbind", "")
	must(t, err)
	now = now.Add(24 * time.Hour)
	p, err := d.Pair(ctx, "a", "invite", "")
	must(t, err)
	_, err = d.Pair(ctx, "b", "join", p.InviteCode)
	must(t, err)
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		st, err := g.Location.LocationShare(ctx)
		if err != nil {
			return err
		}
		if st.Mode != store.LocationOff || st.Revision != 0 || st.CoupleID == pair.ID {
			t.Fatal("consent carried into new pair")
		}
		return nil
	}))
	in.Mode = store.LocationOff
	if _, _, err = d.ChangeLocationShare(ctx, "a", in); !errors.Is(err, store.Conflict) {
		t.Fatal("old device revoked a different pair")
	}
}
