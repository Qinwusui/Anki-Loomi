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
