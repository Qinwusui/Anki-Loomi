-- Only the pair and sequence are public. Offers, acceptances and transfers stay sealed.
CREATE TABLE IF NOT EXISTS habits(
 couple TEXT NOT NULL PRIMARY KEY REFERENCES couples,
 revision INTEGER NOT NULL CHECK(revision > 0), payload BLOB NOT NULL
);
CREATE TRIGGER IF NOT EXISTS clear_habits AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM habits WHERE couple=NEW.id; END;
PRAGMA user_version=25;
