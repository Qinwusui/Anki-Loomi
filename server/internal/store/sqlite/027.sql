-- owner 为空是双方共同收藏，非空仅对应账号可读写。正文始终由原消息提供。
CREATE TABLE IF NOT EXISTS chat_stars(
 couple TEXT NOT NULL REFERENCES couples, message TEXT NOT NULL REFERENCES messages ON DELETE CASCADE,
 owner TEXT NOT NULL, revision TEXT NOT NULL, tags BLOB NOT NULL, PRIMARY KEY(couple,owner,message)
);
CREATE INDEX IF NOT EXISTS star_message ON chat_stars(message);
CREATE INDEX IF NOT EXISTS quoted_message ON messages(quote_msg_id) WHERE quote_msg_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS recalled_sequence ON messages(couple_id,seq) WHERE recalled_at IS NOT NULL;
CREATE TRIGGER IF NOT EXISTS clear_stars AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM chat_stars WHERE couple=NEW.id; END;
CREATE TRIGGER IF NOT EXISTS recall_stars AFTER UPDATE OF recalled_at ON messages WHEN NEW.recalled_at IS NOT NULL
 BEGIN
 DELETE FROM chat_stars WHERE message=NEW.id;
 DELETE FROM message_reactions WHERE couple_id=NEW.couple_id AND message_id=NEW.id;
 UPDATE messages SET quote_msg_id=NULL WHERE quote_msg_id=NEW.id;
 END;
UPDATE messages SET quote_msg_id=NULL WHERE quote_msg_id IN (SELECT id FROM messages WHERE recalled_at IS NOT NULL);
DELETE FROM message_reactions WHERE message_id IN (SELECT id FROM messages WHERE recalled_at IS NOT NULL);
PRAGMA user_version=27;
