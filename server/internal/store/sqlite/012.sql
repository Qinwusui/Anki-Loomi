-- Cloud processing is opt-in for each billing key. Test access is always server controlled.
CREATE TABLE finance_ai_config(id INTEGER PRIMARY KEY CHECK(id=1), enabled INTEGER NOT NULL, key_hash TEXT NOT NULL DEFAULT '');
INSERT INTO finance_ai_config(id,enabled) VALUES(1,0);
CREATE TABLE finance_ai_test(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE);

-- A combined review shares a follow-up budget, never the private payload.
CREATE TABLE finance_ai_groups(
 id TEXT PRIMARY KEY, couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE,
 owner TEXT NOT NULL REFERENCES users(id), testing INTEGER NOT NULL,
 week INTEGER NOT NULL, asked INTEGER NOT NULL DEFAULT 0, retry TEXT NOT NULL DEFAULT ''
);
CREATE INDEX finance_ai_history ON finance_ai_groups(couple,testing,week DESC);
CREATE TABLE finance_ai_reports(
 id TEXT PRIMARY KEY, group_id TEXT NOT NULL REFERENCES finance_ai_groups(id) ON DELETE CASCADE,
 shared INTEGER NOT NULL, created INTEGER NOT NULL, payload BLOB NOT NULL,
 pending TEXT NOT NULL DEFAULT '', UNIQUE(group_id,shared)
);
-- Leases protect the external call across processes. Successful use survives report deletion.
CREATE TABLE finance_ai_slots(
 slot TEXT PRIMARY KEY, until_at INTEGER NOT NULL, holder TEXT NOT NULL, failures INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE finance_ai_tokens(token TEXT PRIMARY KEY, expires INTEGER NOT NULL);
CREATE TRIGGER finance_ai_archive AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
BEGIN
 DELETE FROM finance_ai_groups WHERE couple=NEW.id;
END;
PRAGMA user_version=12;
