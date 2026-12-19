-- No personal memories or candidates. A withdrawn proposal keeps only a replay barrier.
CREATE TABLE IF NOT EXISTS shared_memories(
 couple TEXT NOT NULL REFERENCES couples, id TEXT NOT NULL, author TEXT REFERENCES users,
 accepted INTEGER NOT NULL DEFAULT 0, expires INTEGER NOT NULL, body BLOB, PRIMARY KEY(couple,id)
);
CREATE TRIGGER IF NOT EXISTS clear_memories AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM shared_memories WHERE couple=NEW.id; END;
-- v27 removes the reference on recall. Remember only that the surviving reply
-- is not original material. Never retain the recalled source id or either text.
CREATE TABLE IF NOT EXISTS detached_replies(
 message TEXT PRIMARY KEY REFERENCES messages ON DELETE CASCADE, couple TEXT NOT NULL REFERENCES couples
);
CREATE TRIGGER IF NOT EXISTS exclude_detached_replies AFTER UPDATE OF quote_msg_id ON messages
 WHEN OLD.quote_msg_id IS NOT NULL AND NEW.quote_msg_id IS NULL
  AND NEW.recalled_at IS NULL AND NEW.msg_type IN ('text','markdown')
 BEGIN INSERT OR IGNORE INTO detached_replies(message,couple) VALUES(NEW.id,NEW.couple_id); END;
CREATE TRIGGER IF NOT EXISTS clear_detached_replies AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM detached_replies WHERE couple=NEW.id; END;
CREATE TRIGGER IF NOT EXISTS recall_detached_replies AFTER UPDATE OF recalled_at ON messages WHEN NEW.recalled_at IS NOT NULL
 BEGIN DELETE FROM detached_replies WHERE message=NEW.id; END;
PRAGMA user_version=34;
