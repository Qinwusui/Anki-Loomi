-- Usage is separate from encrypted content. Deleting a draft never refunds a call.
CREATE TABLE life_policy (
 feature TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, maximum INTEGER NOT NULL CHECK(maximum BETWEEN 1 AND 100)
);
INSERT INTO life_policy(feature,maximum) VALUES
 ('review',1),('receipt',5),('date',2),('daily',1),('reflect',1),('memoir',1),('chat',5),('surprise',2),('wish',2);
CREATE TABLE life_consent (
 couple TEXT NOT NULL REFERENCES couples, member TEXT NOT NULL REFERENCES users, revision TEXT NOT NULL,
 PRIMARY KEY(couple,member)
);
CREATE TABLE life_calls (
 token TEXT PRIMARY KEY, feature TEXT NOT NULL REFERENCES life_policy, scope TEXT NOT NULL,
 testing INTEGER NOT NULL, created INTEGER NOT NULL, status TEXT NOT NULL,
 input_tokens INTEGER NOT NULL DEFAULT 0,output_tokens INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX life_usage ON life_calls(feature,created,status,scope,testing);
CREATE TABLE life_drafts (
 id TEXT PRIMARY KEY,couple TEXT NOT NULL REFERENCES couples,owner TEXT NOT NULL REFERENCES users,
 feature TEXT NOT NULL REFERENCES life_policy,testing INTEGER NOT NULL,shared INTEGER NOT NULL DEFAULT 0,
 posted INTEGER NOT NULL DEFAULT 0,created INTEGER NOT NULL,payload BLOB NOT NULL
);
CREATE INDEX life_history ON life_drafts(couple,testing,created DESC);
CREATE TRIGGER life_archive AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
BEGIN
 DELETE FROM life_drafts WHERE couple=NEW.id;
 DELETE FROM life_consent WHERE couple=NEW.id;
END;
PRAGMA user_version=13;
