-- Retain only a version tombstone on deletion to prevent replay of an old creation.
CREATE TABLE IF NOT EXISTS calendar_plans (
 couple TEXT NOT NULL REFERENCES couples, id TEXT NOT NULL,
 owner TEXT NOT NULL REFERENCES users, revision INTEGER NOT NULL,
 status TEXT NOT NULL, payload BLOB, last_action TEXT NOT NULL,
 PRIMARY KEY(couple,id)
);
PRAGMA user_version=21;
