-- Quiz answers have a separate encryption context and never enter daily questions.
CREATE TABLE IF NOT EXISTS pair_quizzes(
 couple TEXT NOT NULL PRIMARY KEY REFERENCES couples,
 revision INTEGER NOT NULL CHECK(revision > 0), payload BLOB NOT NULL
);
CREATE TRIGGER IF NOT EXISTS clear_quizzes AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM pair_quizzes WHERE couple=NEW.id; END;
PRAGMA user_version=37;
