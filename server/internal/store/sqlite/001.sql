CREATE TABLE users(
 id TEXT PRIMARY KEY,email TEXT UNIQUE COLLATE NOCASE NOT NULL,password_hash TEXT NOT NULL,
 nickname TEXT NOT NULL DEFAULT '',avatar_url TEXT DEFAULT '',role TEXT NOT NULL DEFAULT 'user' CHECK(role IN ('user','admin')),created_at INTEGER NOT NULL);
CREATE TABLE email_codes(id TEXT PRIMARY KEY,email TEXT NOT NULL,purpose TEXT CHECK(purpose IN ('register','reset')),code_hash TEXT NOT NULL,expires_at INTEGER NOT NULL,used_at INTEGER);
CREATE INDEX code_lookup ON email_codes(email,purpose,used_at);
CREATE TABLE user_sessions(
 id TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES users,device_id TEXT NOT NULL,device_name TEXT,device_os TEXT,
 refresh_token_hash TEXT UNIQUE NOT NULL,last_ip TEXT,revoked_at INTEGER,expires_at INTEGER NOT NULL);
CREATE UNIQUE INDEX live_device ON user_sessions(user_id,device_id) WHERE revoked_at IS NULL;
CREATE TABLE spent_refresh(hash TEXT PRIMARY KEY,session_id TEXT NOT NULL REFERENCES user_sessions ON DELETE CASCADE);
CREATE TABLE couples(
 id TEXT PRIMARY KEY,user_a_id TEXT NOT NULL REFERENCES users,user_b_id TEXT REFERENCES users,invite_code TEXT UNIQUE,
 love_start_date TEXT DEFAULT '',status TEXT NOT NULL CHECK(status IN ('pending','active','cooling_off','archived')),
 cooling_until INTEGER,created_at INTEGER NOT NULL,CHECK(user_a_id<>user_b_id));
CREATE INDEX cooling_expiry ON couples(cooling_until) WHERE status='cooling_off';
CREATE INDEX couple_a ON couples(user_a_id,status);
CREATE INDEX couple_b ON couples(user_b_id,status);
CREATE TABLE partner_presence(
 user_id TEXT REFERENCES users,couple_id TEXT REFERENCES couples,latitude REAL,longitude REAL,city TEXT,
 fuzzy_distance_only INTEGER,battery_pct INTEGER,is_charging INTEGER,dnd_enabled INTEGER,weather_summary TEXT,temp_c REAL,
 geofence_label TEXT,goodnight_at INTEGER,updated_at INTEGER,PRIMARY KEY(couple_id,user_id));
CREATE TABLE focus_sessions(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,user_id TEXT REFERENCES users,title TEXT,ends_at INTEGER,active INTEGER,created_at INTEGER);
CREATE TABLE media_assets(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,uploader_id TEXT REFERENCES users,mime_type TEXT,size_bytes INTEGER,storage_path TEXT,thumb_path TEXT,duration_sec INTEGER,created_at INTEGER);
CREATE TABLE messages(
 id TEXT PRIMARY KEY,couple_id TEXT NOT NULL REFERENCES couples,sender_id TEXT REFERENCES users,client_msg_id TEXT UNIQUE NOT NULL,
 seq INTEGER NOT NULL,msg_type TEXT CHECK(msg_type IN ('text','image','video','voice','sticker','markdown','quote')),
 content_md TEXT,media_id TEXT REFERENCES media_assets,quote_msg_id TEXT REFERENCES messages,recalled_at INTEGER,read_at INTEGER,created_at INTEGER,UNIQUE(couple_id,seq));
CREATE TABLE plaza_posts(id TEXT PRIMARY KEY,couple_id TEXT NOT NULL REFERENCES couples,author_id TEXT REFERENCES users,title TEXT,content_md TEXT,media_ids_json TEXT,location_name TEXT,created_at INTEGER);
CREATE TABLE plaza_reactions(id TEXT PRIMARY KEY,post_id TEXT NOT NULL REFERENCES plaza_posts,parent_id TEXT REFERENCES plaza_reactions,author_id TEXT REFERENCES users,reaction_type TEXT CHECK(reaction_type IN ('emoji','reply')),emoji TEXT,content TEXT,created_at INTEGER);
CREATE INDEX reaction_parent ON plaza_reactions(post_id,parent_id);
CREATE TABLE finance_accounts(
 id TEXT PRIMARY KEY,couple_id TEXT NOT NULL REFERENCES couples,owner_user_id TEXT REFERENCES users,
 pool_type TEXT NOT NULL CHECK(pool_type IN ('personal','shared')),name TEXT NOT NULL,
 balance_cents INTEGER NOT NULL DEFAULT 0 CHECK(typeof(balance_cents)='integer'),currency TEXT NOT NULL,updated_at INTEGER,created_by TEXT NOT NULL REFERENCES users,
 CHECK((owner_user_id IS NULL)=(pool_type='shared')));
CREATE TABLE finance_transactions(
 id TEXT PRIMARY KEY,couple_id TEXT NOT NULL REFERENCES couples,account_id TEXT NOT NULL REFERENCES finance_accounts,
 to_account_id TEXT REFERENCES finance_accounts,pool_type TEXT NOT NULL,operator_id TEXT NOT NULL REFERENCES users,
 tx_type TEXT CHECK(tx_type IN ('expense','income','transfer')),amount_cents INTEGER NOT NULL CHECK(amount_cents>0),
 category TEXT,note TEXT,receipt_media_id TEXT REFERENCES media_assets,occurred_at INTEGER,created_at INTEGER);
CREATE TABLE anniversaries(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,title TEXT,calendar_type TEXT CHECK(calendar_type IN ('gregorian','lunar')),date_str TEXT,lunar_month INTEGER,lunar_day INTEGER,remind_days_json TEXT,created_at INTEGER);
CREATE TABLE daily_questions(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,title TEXT,created_at INTEGER);
CREATE TABLE daily_answers(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,question_id TEXT REFERENCES daily_questions,author_id TEXT REFERENCES users,content TEXT,created_at INTEGER,UNIQUE(question_id,author_id));
CREATE TABLE time_capsules(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,author_id TEXT REFERENCES users,title TEXT,content TEXT,unlock_at INTEGER NOT NULL,created_at INTEGER);
CREATE TABLE footprints(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,author_id TEXT REFERENCES users,title TEXT,latitude REAL,longitude REAL,created_at INTEGER);
CREATE TABLE wish_items(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,author_id TEXT REFERENCES users,title TEXT,done INTEGER DEFAULT 0,created_at INTEGER);
CREATE TABLE cowatch_rooms(id TEXT PRIMARY KEY,couple_id TEXT REFERENCES couples,author_id TEXT REFERENCES users,title TEXT,url TEXT,created_at INTEGER);
CREATE TABLE app_settings(key TEXT PRIMARY KEY,cipher_value BLOB NOT NULL,updated_at INTEGER);
PRAGMA user_version=1;
