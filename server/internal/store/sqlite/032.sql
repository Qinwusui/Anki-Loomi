-- Only consent generations and the encrypted agreed place belong in durable backups.
CREATE TABLE IF NOT EXISTS meetings(
 couple TEXT PRIMARY KEY REFERENCES couples,
 version TEXT NOT NULL, place BLOB, proposer TEXT NOT NULL DEFAULT '', confirmed INTEGER NOT NULL DEFAULT 0,
 generation TEXT NOT NULL DEFAULT ''
);
CREATE TRIGGER IF NOT EXISTS clear_meetings AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM meetings WHERE couple=NEW.id; END;
PRAGMA user_version=32;
