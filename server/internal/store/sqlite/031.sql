-- The generation survives cancellation so a delayed retry cannot recreate an offer.
CREATE TABLE IF NOT EXISTS focus_invites(
 couple TEXT PRIMARY KEY REFERENCES couples, generation TEXT NOT NULL,
 sender TEXT, minutes INTEGER, title BLOB, expires INTEGER
);
CREATE TABLE IF NOT EXISTS focus_members(
 timer TEXT PRIMARY KEY REFERENCES focus_sessions, run TEXT NOT NULL,
 mode TEXT NOT NULL CHECK(mode IN ('Together','Choice','Solo','Left')),
 local TEXT NOT NULL DEFAULT '', marked INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS focus_run ON focus_members(run);
CREATE INDEX IF NOT EXISTS focus_clock ON focus_sessions(couple_id,user_id,active,ends_at);
CREATE TRIGGER IF NOT EXISTS pause_duo AFTER UPDATE OF status ON couples WHEN NEW.status='cooling_off'
 BEGIN
 UPDATE focus_invites SET generation=lower(hex(randomblob(16))),sender=NULL,title=NULL,expires=NULL WHERE couple=NEW.id;
 UPDATE focus_sessions SET active=0 WHERE couple_id=NEW.id AND ends_at>NEW.cooling_until-86400 AND id IN (SELECT timer FROM focus_members);
 END;
CREATE TRIGGER IF NOT EXISTS clear_duo AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN
 DELETE FROM focus_invites WHERE couple=NEW.id;
 DELETE FROM focus_members WHERE timer IN (SELECT id FROM focus_sessions WHERE couple_id=NEW.id);
 DELETE FROM focus_sessions WHERE couple_id=NEW.id;
 END;
PRAGMA user_version=31;
