-- A transfer can participate in one jar only. Deleting a goal leaves the reviewed shared snapshot.
CREATE TABLE finance_jars(
 couple TEXT NOT NULL REFERENCES couples(id), revision INTEGER NOT NULL, id TEXT NOT NULL,
 actor TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL, jar TEXT NOT NULL,
 name TEXT NOT NULL, currency TEXT NOT NULL, amount INTEGER NOT NULL, monthly INTEGER NOT NULL,
 wish TEXT UNIQUE REFERENCES wish_items(id) ON DELETE SET NULL,
 goal TEXT UNIQUE REFERENCES life_drafts(id) ON DELETE SET NULL,
 transfer TEXT UNIQUE REFERENCES finance_transactions(id) ON DELETE RESTRICT,
 PRIMARY KEY(couple,revision), UNIQUE(couple,id)
);
PRAGMA user_version=18;
