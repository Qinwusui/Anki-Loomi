ALTER TABLE couples ADD COLUMN space_cover_media_id TEXT NOT NULL DEFAULT '';
ALTER TABLE couples ADD COLUMN space_bio TEXT NOT NULL DEFAULT '';

ALTER TABLE plaza_posts ADD COLUMN mood TEXT NOT NULL DEFAULT '';
ALTER TABLE plaza_posts ADD COLUMN weather TEXT NOT NULL DEFAULT '';
ALTER TABLE plaza_posts ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0;
ALTER TABLE plaza_posts ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;

CREATE TABLE plaza_albums(
 id TEXT PRIMARY KEY,
 couple_id TEXT NOT NULL REFERENCES couples,
 name TEXT NOT NULL,
 description TEXT NOT NULL DEFAULT '',
 cover_media_id TEXT NOT NULL DEFAULT '',
 created_by TEXT NOT NULL REFERENCES users,
 created_at INTEGER NOT NULL
);
CREATE INDEX album_couple ON plaza_albums(couple_id, created_at);

CREATE TABLE plaza_album_photos(
 id TEXT PRIMARY KEY,
 album_id TEXT NOT NULL REFERENCES plaza_albums ON DELETE CASCADE,
 couple_id TEXT NOT NULL REFERENCES couples,
 media_id TEXT NOT NULL REFERENCES media_assets,
 caption TEXT NOT NULL DEFAULT '',
 uploader_id TEXT NOT NULL REFERENCES users,
 created_at INTEGER NOT NULL
);
CREATE INDEX album_photo_lookup ON plaza_album_photos(album_id, created_at);

CREATE TABLE plaza_guestbook(
 id TEXT PRIMARY KEY,
 couple_id TEXT NOT NULL REFERENCES couples,
 author_id TEXT NOT NULL REFERENCES users,
 content TEXT NOT NULL,
 reply_content TEXT NOT NULL DEFAULT '',
 reply_author_id TEXT NOT NULL DEFAULT '',
 replied_at INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL
);
CREATE INDEX guestbook_couple ON plaza_guestbook(couple_id, created_at);

PRAGMA user_version = 3;
