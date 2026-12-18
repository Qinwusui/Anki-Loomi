-- The sealed version includes both the schedule and the append-only signed history.
CREATE TABLE IF NOT EXISTS chores(
 couple TEXT NOT NULL REFERENCES couples, id TEXT NOT NULL,
 revision INTEGER NOT NULL CHECK(revision > 0), payload BLOB,
 PRIMARY KEY(couple,id)
);
CREATE TRIGGER IF NOT EXISTS clear_chores AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM chores WHERE couple=NEW.id; END;
PRAGMA user_version=24;
