-- 暂存期间不产生消息。原件和预览均由同一条消息控制下载权限。
ALTER TABLE messages ADD COLUMN attachments_json TEXT;
CREATE TABLE chat_parts(
 couple_id TEXT NOT NULL REFERENCES couples,
 sender_id TEXT NOT NULL REFERENCES users,
 client_msg_id TEXT NOT NULL,
 part_index INTEGER NOT NULL CHECK(part_index BETWEEN 0 AND 8),
 media_id TEXT NOT NULL UNIQUE REFERENCES media_assets,
 thumb_id TEXT UNIQUE REFERENCES media_assets,
 kind TEXT NOT NULL CHECK(kind IN ('image','video','file')),
 name TEXT NOT NULL, mime TEXT NOT NULL, duration_ms INTEGER NOT NULL,
 message_id TEXT REFERENCES messages,
 PRIMARY KEY(couple_id,sender_id,client_msg_id,part_index)
) WITHOUT ROWID;

-- 取消先于在途上传时也需阻止同一任务重新落盘。
CREATE TABLE chat_cancelled(
 couple_id TEXT NOT NULL REFERENCES couples,
 sender_id TEXT NOT NULL REFERENCES users,
 client_msg_id TEXT NOT NULL,
 PRIMARY KEY(couple_id,sender_id,client_msg_id)
) WITHOUT ROWID;
PRAGMA user_version = 10;
