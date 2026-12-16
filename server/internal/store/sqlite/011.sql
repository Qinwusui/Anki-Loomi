-- Decisions are encrypted independently. Sequence is only used to order the couple's history.
CREATE TABLE decisions (
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 id TEXT NOT NULL UNIQUE,
 couple_id TEXT NOT NULL REFERENCES couples(id),
 payload BLOB NOT NULL
);
CREATE INDEX decisions_latest ON decisions(couple_id,seq DESC);
PRAGMA user_version = 11;
