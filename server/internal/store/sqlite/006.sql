ALTER TABLE messages ADD COLUMN quote_post_id TEXT;
ALTER TABLE messages ADD COLUMN quote_post_author_id TEXT;
ALTER TABLE messages ADD COLUMN quote_post_title TEXT;
ALTER TABLE messages ADD COLUMN quote_post_excerpt TEXT;
ALTER TABLE messages ADD COLUMN quote_post_media_id TEXT;

ALTER TABLE messages ADD COLUMN quote_tx_id TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_type TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_category TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_amount_cents INTEGER;
ALTER TABLE messages ADD COLUMN quote_tx_currency TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_account_name TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_to_account_name TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_operator_id TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_note TEXT;
ALTER TABLE messages ADD COLUMN quote_tx_occurred_at INTEGER;
ALTER TABLE messages ADD COLUMN quote_tx_receipt_media_id TEXT;

PRAGMA user_version = 6;
