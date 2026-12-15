ALTER TABLE messages ADD COLUMN quote_question_id TEXT;
ALTER TABLE messages ADD COLUMN quote_question_title TEXT;
ALTER TABLE messages ADD COLUMN quote_question_answers_json TEXT;

ALTER TABLE partner_presence ADD COLUMN location_accuracy REAL NOT NULL DEFAULT 0;

PRAGMA user_version = 5;
