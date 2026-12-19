-- One current, encrypted status per user. Tickets live only until consumed or timed out.
CREATE TABLE IF NOT EXISTS pair_moments(
 couple TEXT NOT NULL REFERENCES couples, member TEXT NOT NULL REFERENCES users,
 body BLOB, expires INTEGER NOT NULL DEFAULT 0, receiving INTEGER NOT NULL DEFAULT 1,
 last_pat INTEGER NOT NULL DEFAULT 0, ticket TEXT,
 PRIMARY KEY(couple,member)
);
CREATE INDEX IF NOT EXISTS moment_expiry ON pair_moments(expires) WHERE body IS NOT NULL;
CREATE TRIGGER IF NOT EXISTS clear_moments AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM pair_moments WHERE couple=NEW.id; END;
CREATE TRIGGER IF NOT EXISTS pause_moments AFTER UPDATE OF status ON couples WHEN NEW.status='cooling_off'
 BEGIN UPDATE pair_moments SET ticket=NULL,body=NULL,expires=0 WHERE couple=NEW.id; END;
PRAGMA user_version=30;
