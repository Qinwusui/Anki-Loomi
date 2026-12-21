-- Keep an empty revision on unlink so an older preview cannot restore the location.
CREATE TABLE finance_places(
 couple TEXT NOT NULL REFERENCES couples(id),
 tx TEXT PRIMARY KEY REFERENCES finance_transactions(id) ON DELETE CASCADE,
 revision INTEGER NOT NULL,
 payload BLOB
);
CREATE INDEX finance_places_pair ON finance_places(couple);
CREATE TRIGGER clear_finance_places AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM finance_places WHERE couple=NEW.id; END;
PRAGMA user_version=19;
