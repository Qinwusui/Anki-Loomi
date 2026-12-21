-- Retain an empty idempotency record after withdrawal to reject delayed retries.
CREATE TABLE IF NOT EXISTS desk_notes(
 seq INTEGER PRIMARY KEY AUTOINCREMENT, couple TEXT NOT NULL REFERENCES couples,
 id TEXT NOT NULL, sender TEXT NOT NULL REFERENCES users, created INTEGER NOT NULL,
 active INTEGER NOT NULL DEFAULT 1, body BLOB, UNIQUE(couple,id)
);
CREATE INDEX IF NOT EXISTS desk_history ON desk_notes(couple,seq) WHERE body IS NOT NULL;
CREATE INDEX IF NOT EXISTS desk_rotation ON desk_notes(couple,seq) WHERE active=1 AND body IS NOT NULL;
CREATE TRIGGER IF NOT EXISTS clear_desk AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM desk_notes WHERE couple=NEW.id; END;
PRAGMA user_version=29;
