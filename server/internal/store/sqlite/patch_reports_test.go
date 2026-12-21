package sqlite

import (
	"path/filepath"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/updates"
	"github.com/google/uuid"
)

// TestPatchReportsMigrationRace preserves legacy totals, then races duplicate
// failures against each other. A rollback is separate from a merge failure.
func TestPatchReportsMigrationRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	_, err := d.db.ExecContext(ctx, `DROP TABLE IF EXISTS update_patch_reports;
 PRAGMA user_version=38;
 INSERT INTO update_releases(channel,version,patch,base_id,version_name,patch_mode,changelog,size,sha256,pin,config,withdrawal,status,published_once,percent,created_at,updated_at)
 VALUES ('release',5,2,'base','v','prompt','',3,'hash','pin',x'01',x'02','published',1,100,1,1);
 INSERT INTO update_counts VALUES(1,'merge_failed','merge',15);`)
	must(t, err)
	path := filepath.Join(t.TempDir(), "v38.db")
	must(t, d.Backup(ctx, path))
	db, err := Open(ctx, path, config.Config{Master: d.key})
	must(t, err)
	defer func() { must(t, db.Close()) }()
	e := updates.Event{Channel: "release", InstallID: uuid.NewString(), Version: 5, TargetVersion: 5, TargetPatch: 2, Event: "merge_failed", Reason: "merge"}
	expect := func(status updates.Status, merged int64) {
		t.Helper()
		board, err := db.UpdateDashboard(ctx)
		must(t, err)
		item := board.Items[0]
		if item.Status != status || item.Events["merge_failed"] != merged {
			t.Fatalf("state %s, merge failures %d", item.Status, item.Events["merge_failed"])
		}
	}
	expect(updates.Published, 15)
	results := make(chan error, 16)
	for range cap(results) {
		go func() { results <- db.ReportUpdate(ctx, e) }()
	}
	for range cap(results) {
		must(t, <-results)
	}
	expect(updates.Paused, 31)
	_, err = db.db.ExecContext(ctx, "UPDATE update_releases SET status='published'")
	must(t, err)
	must(t, db.ReportUpdate(ctx, e))
	expect(updates.Published, 32)
	e.Event, e.Reason = "rollback", "load"
	must(t, db.ReportUpdate(ctx, e))
	expect(updates.Paused, 32)
}

// TestPatchOfferPaused preserves the signed APK and an older revocation when a
// concurrent pause prevents recording the selected patch after enumeration.
func TestPatchOfferPaused(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	_, err := d.db.ExecContext(ctx, `INSERT INTO update_releases(channel,version,patch,base_id,version_name,patch_mode,changelog,size,sha256,pin,config,withdrawal,status,published_once,percent,created_at,updated_at)
 VALUES ('release',6,0,'next','v','prompt','',3,'full','pin',x'11',x'12','published',1,100,1,1),
 ('release',5,2,'base','v','prompt','',3,'hash','pin',x'21',x'22','published',1,100,1,1),
 ('release',5,1,'base','v','prompt','',3,'older','pin',x'31',x'32','withdrawn',1,100,1,1);
 CREATE TRIGGER skip_offer BEFORE INSERT ON update_patch_reports BEGIN
  UPDATE update_releases SET status='paused' WHERE id=NEW.release;
  SELECT RAISE(IGNORE);
 END;`)
	must(t, err)
	expectWithoutPatch := func() {
		t.Helper()
		got, err := d.UpdateConfig(ctx, updates.Query{Channel: "release", Version: 5, Device: uuid.NewString(), BaseID: "base", Pin: "pin"})
		must(t, err)
		if string(got) != "\x0a\x01\x11\x0a\x01\x32" {
			t.Fatalf("lost full or withdrawal: %x", got)
		}
	}
	expectWithoutPatch()
	_, err = d.db.ExecContext(ctx, `DROP TRIGGER skip_offer;
 UPDATE update_releases SET status='published' WHERE id=2;
 CREATE TRIGGER fail_offer BEFORE INSERT ON update_patch_reports BEGIN
  SELECT RAISE(ABORT,'recording failed');
 END;`)
	must(t, err)
	expectWithoutPatch()
}

// TestPatchOfferSameTimestamp proves an unchanged millisecond timestamp cannot
// authorize a device after any one of the three rollout controls changed.
func TestPatchOfferSameTimestamp(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	device, account := uuid.NewString(), uuid.NewString()
	_, err := d.db.ExecContext(ctx, `INSERT INTO update_releases(id,channel,version,patch,base_id,version_name,patch_mode,changelog,size,sha256,pin,config,withdrawal,status,published_once,percent,created_at,updated_at)
 VALUES (1,'release',5,2,'base','v','prompt','',3,'hash','pin',x'01',x'02','published',1,0,1,1)`)
	must(t, err)
	for _, offer := range []patchOffer{
		{id: 1, updated: 1, percent: 100, devices: "[]", accounts: "[]"},
		{id: 1, updated: 1, percent: 0, devices: `["` + device + `"]`, accounts: "[]"},
		{id: 1, updated: 1, percent: 0, devices: "[]", accounts: `["` + account + `"]`},
	} {
		allowed, err := d.recordPatchOffer(ctx, offer, device)
		must(t, err)
		if allowed {
			t.Fatalf("stale scope accepted at timestamp %d", offer.updated)
		}
	}
	var offers int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM update_patch_reports").Scan(&offers))
	if offers != 0 {
		t.Fatal("unexpected stale offer")
	}
}
