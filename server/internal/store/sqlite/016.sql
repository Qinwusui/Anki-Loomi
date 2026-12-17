-- Chat cards are created only by trusted server workflows. Each partner reads independently.
ALTER TABLE messages ADD COLUMN bot_card TEXT;
ALTER TABLE messages ADD COLUMN bot_own_read INTEGER;
ALTER TABLE messages ADD COLUMN bot_key TEXT;
CREATE UNIQUE INDEX bot_once ON messages(couple_id,bot_key) WHERE bot_key IS NOT NULL;
CREATE TABLE bot_outbox(mid TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,revision INTEGER NOT NULL);
CREATE TABLE bot_reviews(mid TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,started INTEGER);
ALTER TABLE life_drafts ADD COLUMN released_daily INTEGER NOT NULL DEFAULT 0;
CREATE TABLE chat_image_tags(message_id TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE, labels TEXT NOT NULL);
CREATE TABLE bot_commands (couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE, owner TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, id TEXT NOT NULL, created INTEGER NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(couple,owner,id));
CREATE TABLE bot_schedule(couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE, kind TEXT NOT NULL, slot INTEGER NOT NULL, begun INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, payload BLOB, PRIMARY KEY(couple,kind,slot));
CREATE TABLE bot_profiles(id TEXT PRIMARY KEY,couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE,owner TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,source TEXT NOT NULL,payload BLOB NOT NULL,updated_at INTEGER NOT NULL,manual INTEGER NOT NULL DEFAULT 0);
CREATE INDEX bot_profile_pair ON bot_profiles(couple,owner);
CREATE TRIGGER bot_archive AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
BEGIN
 DELETE FROM bot_commands WHERE couple=NEW.id;
 DELETE FROM bot_schedule WHERE couple=NEW.id;
 DELETE FROM bot_profiles WHERE couple=NEW.id;
 DELETE FROM chat_image_tags WHERE message_id IN (SELECT id FROM messages WHERE couple_id=NEW.id);
END;
CREATE TRIGGER bot_recall AFTER UPDATE OF recalled_at ON messages WHEN NEW.recalled_at IS NOT NULL
BEGIN
 DELETE FROM chat_image_tags WHERE message_id=NEW.id;
 DELETE FROM bot_outbox WHERE mid=NEW.id;
END;
CREATE TABLE bot_batch_entries(batch TEXT NOT NULL, tx_id TEXT PRIMARY KEY REFERENCES finance_transactions(id) ON DELETE CASCADE);
CREATE INDEX bot_batch_lookup ON bot_batch_entries(batch);
PRAGMA user_version=16;
