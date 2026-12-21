-- All checklist content, including assignment, is sealed. A removed ID cannot be reused.
CREATE TABLE IF NOT EXISTS todos (
 couple TEXT NOT NULL REFERENCES couples, id TEXT NOT NULL,
 revision INTEGER NOT NULL, payload BLOB, last_actor TEXT NOT NULL,
 last_action TEXT NOT NULL, PRIMARY KEY(couple,id)
);
PRAGMA user_version=22;
