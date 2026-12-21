-- 只检索当前发送者、配对与到期时间，正文、类型和附件名称密封保存。
CREATE TABLE IF NOT EXISTS scheduled(
 id TEXT PRIMARY KEY, couple TEXT NOT NULL REFERENCES couples, author TEXT NOT NULL REFERENCES users,
 due INTEGER NOT NULL, revision INTEGER NOT NULL, payload BLOB NOT NULL
);
CREATE INDEX IF NOT EXISTS scheduled_due ON scheduled(due);
CREATE INDEX IF NOT EXISTS scheduled_author ON scheduled(couple,author);
CREATE TRIGGER IF NOT EXISTS clear_scheduled AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM scheduled WHERE couple=NEW.id; END;
PRAGMA user_version=26;
