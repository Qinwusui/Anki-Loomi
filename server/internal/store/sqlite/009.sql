-- Only the encrypted payload belongs to the card. Recall removes it atomically.
CREATE TABLE cycle_chat_cards(
 message_id TEXT PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
 card_cipher BLOB NOT NULL
);
CREATE TRIGGER recall_cycle_chat_card AFTER UPDATE OF recalled_at ON messages
WHEN NEW.recalled_at IS NOT NULL
BEGIN
 DELETE FROM cycle_chat_cards WHERE message_id=NEW.id;
END;

-- Keep a keyed digest of consumed previews even after recall. It contains
-- no selection or health data and cannot be used as a preview credential.
CREATE TABLE cycle_chat_used(
 digest TEXT PRIMARY KEY NOT NULL
) WITHOUT ROWID;
PRAGMA user_version = 9;
