-- Metadata and signed tombstones outlive manual artifact deletion.
CREATE TABLE update_releases(
 id INTEGER PRIMARY KEY,
 channel TEXT NOT NULL CHECK(channel IN ('debug','release')),
 version INTEGER NOT NULL,
 patch INTEGER NOT NULL,
 base_id TEXT NOT NULL,
 version_name TEXT NOT NULL,
 patch_mode TEXT NOT NULL,
 changelog TEXT NOT NULL,
 size INTEGER NOT NULL,
 sha256 TEXT NOT NULL,
 pin TEXT NOT NULL,
 config BLOB NOT NULL,
 withdrawal BLOB NOT NULL,
 status TEXT NOT NULL DEFAULT 'draft' CHECK(status IN ('draft','published','paused','withdrawn')),
 published_once INTEGER NOT NULL DEFAULT 0,
 percent INTEGER NOT NULL DEFAULT 0 CHECK(percent BETWEEN 0 AND 100),
 devices TEXT NOT NULL DEFAULT '[]',
 accounts TEXT NOT NULL DEFAULT '[]',
 created_at INTEGER NOT NULL,
 updated_at INTEGER NOT NULL,
 cleaned INTEGER NOT NULL DEFAULT 0 CHECK(cleaned=0 OR status='withdrawn'),
 last_failure TEXT NOT NULL DEFAULT '',
 UNIQUE(channel,version,patch)
);
CREATE INDEX update_artifacts ON update_releases(sha256) WHERE cleaned=0;
CREATE TABLE update_token(id INTEGER PRIMARY KEY CHECK(id=1), digest BLOB NOT NULL);
-- One row per current installation. No account identity or raw installation ID.
CREATE TABLE update_installations(
 channel TEXT NOT NULL, installation BLOB NOT NULL, version INTEGER NOT NULL, patch INTEGER NOT NULL,
 PRIMARY KEY(channel,installation)
) WITHOUT ROWID;
CREATE TABLE update_counts(
 release INTEGER NOT NULL REFERENCES update_releases(id),
 event TEXT NOT NULL, reason TEXT NOT NULL, count INTEGER NOT NULL,
 PRIMARY KEY(release,event,reason)
) WITHOUT ROWID;
PRAGMA user_version=14;
