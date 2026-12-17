-- Release completed reservations, preserving live locks and failure cooldowns.
DELETE FROM finance_ai_slots WHERE holder='used';
-- The lock belongs to a scope across week boundaries. Keep the latest lease.
INSERT OR REPLACE INTO finance_ai_slots(slot,until_at,holder,failures)
 SELECT substr(slot,instr(slot,':')+1),until_at,holder,failures FROM finance_ai_slots
 WHERE slot GLOB '[0-9]*:*' ORDER BY until_at;
DELETE FROM finance_ai_slots WHERE slot GLOB '[0-9]*:*';
ALTER TABLE finance_ai_slots ADD COLUMN failed_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE life_policy DROP COLUMN maximum;
CREATE TABLE ai_requests(
 id TEXT PRIMARY KEY, owner TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE,
 testing INTEGER NOT NULL, domain TEXT NOT NULL, expires INTEGER NOT NULL,
 acknowledged INTEGER NOT NULL DEFAULT 0, payload BLOB NOT NULL
);
CREATE INDEX ai_inbox ON ai_requests(owner,couple,testing,domain,acknowledged);
CREATE INDEX ai_expiry ON ai_requests(expires);
-- Cancel can arrive before confirmation. Match the original owner and mode.
CREATE TABLE ai_cancellations(
 id TEXT NOT NULL, owner TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 couple TEXT NOT NULL REFERENCES couples(id) ON DELETE CASCADE,
 testing INTEGER NOT NULL, domain TEXT NOT NULL, expires INTEGER NOT NULL,
 PRIMARY KEY(id,owner,couple,testing,domain)
);
CREATE TRIGGER ai_archive AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
BEGIN
 DELETE FROM ai_requests WHERE couple=NEW.id;
 DELETE FROM ai_cancellations WHERE couple=NEW.id;
END;
PRAGMA user_version=15;
