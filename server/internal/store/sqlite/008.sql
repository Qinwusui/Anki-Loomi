-- Empty gender is reserved for pre-migration and seeded accounts.
ALTER TABLE users ADD COLUMN gender TEXT NOT NULL DEFAULT '' CHECK(gender IN ('','male','female'));
CREATE TRIGGER immutable_gender BEFORE UPDATE OF gender ON users
WHEN OLD.gender != '' AND NEW.gender != OLD.gender
BEGIN
 SELECT RAISE(ABORT, 'immutable gender');
END;

-- NULL book is the untouched empty record. Unbind can invalidate a pending
-- first consent without needing to read or decrypt the owner's private data.
CREATE TABLE cycle_books(
 owner_id TEXT PRIMARY KEY NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 revision INTEGER NOT NULL CHECK(typeof(revision)='integer' AND revision>0),
 book_cipher BLOB,
 grant_cipher BLOB
);
PRAGMA user_version = 8;
