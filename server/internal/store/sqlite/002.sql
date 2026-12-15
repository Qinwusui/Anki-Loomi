ALTER TABLE couples ADD COLUMN next_meeting_date TEXT NOT NULL DEFAULT '';
ALTER TABLE couples ADD COLUMN next_meeting_note TEXT NOT NULL DEFAULT '';
PRAGMA user_version = 2;
