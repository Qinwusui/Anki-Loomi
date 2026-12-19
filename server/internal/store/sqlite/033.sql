-- Only routing and authorization fields are indexed. Names and ink stay in sealed events.
CREATE TABLE IF NOT EXISTS board_ops(
 couple TEXT NOT NULL REFERENCES couples, seq INTEGER NOT NULL, id TEXT NOT NULL, board TEXT NOT NULL,
 actor TEXT NOT NULL REFERENCES users, kind TEXT NOT NULL, target TEXT NOT NULL, source TEXT NOT NULL,
 base INTEGER NOT NULL, body BLOB NOT NULL, PRIMARY KEY(couple,seq), UNIQUE(couple,id)
);
CREATE INDEX IF NOT EXISTS board_version ON board_ops(couple,board,seq);
CREATE INDEX IF NOT EXISTS board_clear ON board_ops(couple,board,seq) WHERE kind='clear';
CREATE INDEX IF NOT EXISTS board_target ON board_ops(couple,board,target,seq) WHERE target!='';
CREATE TRIGGER IF NOT EXISTS clear_boards AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM board_ops WHERE couple=NEW.id; END;
PRAGMA user_version=33;
