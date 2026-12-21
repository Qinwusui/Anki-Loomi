-- Only the current pair can resume. Archiving removes both game snapshots.
CREATE TABLE IF NOT EXISTS pair_lines(
 couple TEXT NOT NULL PRIMARY KEY REFERENCES couples,
 revision INTEGER NOT NULL CHECK(revision > 0), payload BLOB NOT NULL
);
CREATE TRIGGER IF NOT EXISTS clear_lines AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM pair_lines WHERE couple=NEW.id; END;
PRAGMA user_version=38;
