-- Legacy aggregate counts cannot identify distinct installations. Start a
-- separate per-release ledger, including eligibility for delayed reports.
CREATE TABLE IF NOT EXISTS update_patch_reports(
 release INTEGER NOT NULL REFERENCES update_releases(id),
 installation BLOB NOT NULL,
 event TEXT NOT NULL,
 PRIMARY KEY(release,installation,event)
) WITHOUT ROWID;
PRAGMA user_version=39;
