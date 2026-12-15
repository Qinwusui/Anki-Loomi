CREATE TABLE message_reactions(
 id TEXT PRIMARY KEY,
 couple_id TEXT NOT NULL REFERENCES couples,
 message_id TEXT NOT NULL REFERENCES messages ON DELETE CASCADE,
 user_id TEXT NOT NULL REFERENCES users,
 emoji TEXT NOT NULL,
 created_at INTEGER NOT NULL,
 UNIQUE(message_id, user_id, emoji)
);
CREATE INDEX msg_react_couple ON message_reactions(couple_id, message_id);

PRAGMA user_version = 4;
