-- Source scope stays independent from visibility. Existing groups retain their original audience.
ALTER TABLE finance_ai_groups ADD COLUMN private INTEGER NOT NULL DEFAULT 0 CHECK(private IN (0,1));
PRAGMA user_version=20;
