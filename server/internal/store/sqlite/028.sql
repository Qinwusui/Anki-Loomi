-- Shared metadata only. Private pins, snoozes and quiet hours stay on device.
CREATE TABLE IF NOT EXISTS chat_pins(
 couple TEXT NOT NULL REFERENCES couples, message TEXT PRIMARY KEY REFERENCES messages ON DELETE CASCADE,
 at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS pins_by_pair ON chat_pins(couple);
-- Terminal rows prohibit a new invitation, for that sender.
CREATE TABLE IF NOT EXISTS chat_invites(
 couple TEXT NOT NULL REFERENCES couples, message TEXT NOT NULL REFERENCES messages ON DELETE CASCADE,
 sender TEXT NOT NULL REFERENCES users, at INTEGER NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('pending','accepted','declined','canceled','claimed')), PRIMARY KEY(message,sender)
);
CREATE INDEX IF NOT EXISTS invites_by_pair ON chat_invites(couple,at);
CREATE TABLE IF NOT EXISTS chat_muted(
 couple TEXT NOT NULL REFERENCES couples, owner TEXT NOT NULL REFERENCES users, PRIMARY KEY(couple,owner)
);
-- A single daily counter per sender survives recall, deletion and pair changes.
CREATE TABLE IF NOT EXISTS chat_quota(
 sender TEXT PRIMARY KEY REFERENCES users ON DELETE CASCADE, day INTEGER NOT NULL, used INTEGER NOT NULL
);
CREATE TRIGGER IF NOT EXISTS clear_focus AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN
 DELETE FROM chat_pins WHERE couple=NEW.id;
 DELETE FROM chat_invites WHERE couple=NEW.id;
 DELETE FROM chat_muted WHERE couple=NEW.id;
 END;
CREATE TRIGGER IF NOT EXISTS recall_focus AFTER UPDATE OF recalled_at ON messages WHEN NEW.recalled_at IS NOT NULL
 BEGIN
 DELETE FROM chat_pins WHERE message=NEW.id;
 DELETE FROM chat_invites WHERE message=NEW.id;
 END;
PRAGMA user_version=28;
