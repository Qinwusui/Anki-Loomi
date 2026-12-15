package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"errors"
	"github.com/google/uuid"
)

const messages = "SELECT id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,media_id,quote_msg_id,recalled_at,read_at,created_at FROM messages WHERE couple_id=?"

// History returns a bounded page. Clients continue from the last sequence.
func (s *scope) History(ctx context.Context, after int64) (store.Rows, error) {
	return list(ctx, s.t, messages+" AND seq>? ORDER BY seq LIMIT 100", s.cid, after)
}

// Send binds retries to the original author and never broadcasts a duplicate.
func (s *scope) Send(ctx context.Context, m store.Message) (store.Row, bool, error) {
	if !s.write {
		return nil, false, store.Forbidden
	}
	key, e := uuid.Parse(m.ClientMsgID)
	if e != nil || key.Version() != 7 || key.Variant() != uuid.RFC4122 || key.String() != m.ClientMsgID {
		return nil, false, store.Bad
	}
	old, e := one(list(ctx, s.t, messages+" AND client_msg_id=?", s.cid, m.ClientMsgID))
	if e == nil {
		if old["sender_id"] != s.uid {
			return nil, false, store.Conflict
		}
		return old, false, nil
	}
	if !errors.Is(e, store.Missing) {
		return nil, false, e
	}
	switch m.MsgType {
	case "text", "markdown":
		if m.ContentMD == "" {
			return nil, false, store.Bad
		}
	case "video", "image", "voice":
		if m.MediaID == "" {
			return nil, false, store.Bad
		}
	case "sticker":
		if m.MediaID == "" && m.ContentMD == "" {
			return nil, false, store.Bad
		}
	case "quote":
		if m.QuoteMsgID == "" {
			return nil, false, store.Bad
		}
	default:
		return nil, false, store.Bad
	}
	if m.MediaID != "" {
		if _, e = s.Media(ctx, m.MediaID); e != nil {
			return nil, false, e
		}
	}
	if m.QuoteMsgID != "" {
		var x int
		if e = s.t.QueryRowContext(ctx, "SELECT 1 FROM messages WHERE couple_id=? AND id=?", s.cid, m.QuoteMsgID).Scan(&x); e != nil {
			return nil, false, e
		}
	}
	mid := id()
	e = exec(ctx, s.t, `INSERT INTO messages SELECT ?,?,?,?,coalesce(max(seq),0)+1,?,?,nullif(?,''),nullif(?,''),NULL,NULL,? FROM messages WHERE couple_id=?`, mid, s.cid, s.uid, m.ClientMsgID, m.MsgType, m.ContentMD, m.MediaID, m.QuoteMsgID, s.now, s.cid)
	if e != nil {
		return nil, false, e
	}
	row, e := one(list(ctx, s.t, messages+" AND id=?", s.cid, mid))
	return row, true, e
}
func (s *scope) Recall(ctx context.Context, mid string) error {
	if !s.write {
		return store.Forbidden
	}
	return change(ctx, s.t, "UPDATE messages SET recalled_at=?,content_md='',media_id=NULL,quote_msg_id=NULL WHERE couple_id=? AND sender_id=? AND id=? AND recalled_at IS NULL", s.now, s.cid, s.uid, mid)
}
func (s *scope) Read(ctx context.Context, seq int64) error {
	if !s.write {
		return store.Forbidden
	}
	return exec(ctx, s.t, "UPDATE messages SET read_at=? WHERE couple_id=? AND sender_id<>? AND seq<=? AND read_at IS NULL", s.now, s.cid, s.uid, seq)
}
func (s *scope) Media(ctx context.Context, mid string) (store.Media, error) {
	var m store.Media
	e := s.t.QueryRowContext(ctx, "SELECT id,mime_type,size_bytes,storage_path,duration_sec FROM media_assets WHERE id=? AND couple_id=?", mid, s.cid).Scan(&m.ID, &m.MimeType, &m.SizeBytes, &m.StoragePath, &m.DurationSec)
	if errors.Is(e, sql.ErrNoRows) {
		e = store.Missing
	}
	return m, e
}
func (s *scope) Attach(ctx context.Context, m store.Media) error {
	if !s.write {
		return store.Forbidden
	}
	return exec(ctx, s.t, "INSERT INTO media_assets VALUES(?,?,?,?,?,?,NULL,?,?)", m.ID, s.cid, s.uid, m.MimeType, m.SizeBytes, m.StoragePath, m.DurationSec, s.now)
}

func (s *scope) MessageReactions(ctx context.Context) (store.Rows, error) {
	return list(ctx, s.t, "SELECT id,message_id,user_id,emoji,created_at FROM message_reactions WHERE couple_id=? ORDER BY created_at ASC", s.cid)
}

func (s *scope) ToggleMessageReaction(ctx context.Context, mid, emoji string) (store.Row, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if emoji == "" || len(emoji) > 32 {
		return nil, store.Bad
	}
	var recalled sql.NullInt64
	if e := s.t.QueryRowContext(ctx, "SELECT recalled_at FROM messages WHERE couple_id=? AND id=?", s.cid, mid).Scan(&recalled); e != nil {
		return nil, e
	}
	if recalled.Valid {
		return nil, store.Conflict
	}
	var existing string
	err := s.t.QueryRowContext(ctx, "SELECT id FROM message_reactions WHERE couple_id=? AND message_id=? AND user_id=? AND emoji=?", s.cid, mid, s.uid, emoji).Scan(&existing)
	if err == nil && existing != "" {
		if e := change(ctx, s.t, "DELETE FROM message_reactions WHERE id=?", existing); e != nil {
			return nil, e
		}
		return store.Row{
			"id": existing, "message_id": mid, "user_id": s.uid,
			"emoji": emoji, "created_at": s.now, "deleted": true,
		}, nil
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}
	rid := id()
	if e := exec(ctx, s.t, "INSERT INTO message_reactions VALUES(?,?,?,?,?,?)", rid, s.cid, mid, s.uid, emoji, s.now); e != nil {
		return nil, e
	}
	return store.Row{
		"id": rid, "message_id": mid, "user_id": s.uid,
		"emoji": emoji, "created_at": s.now, "deleted": false,
	}, nil
}

func (s *scope) NudgeMessage(ctx context.Context) (store.Row, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	cid, e := uuid.NewV7()
	if e != nil {
		return nil, e
	}
	mid := id()
	if e = exec(ctx, s.t, `INSERT INTO messages SELECT ?,?,?,?,coalesce(max(seq),0)+1,'text','[[loomi:nudge]]',NULL,NULL,NULL,NULL,? FROM messages WHERE couple_id=?`,
		mid, s.cid, s.uid, cid.String(), s.now, s.cid); e != nil {
		return nil, e
	}
	return one(list(ctx, s.t, messages+" AND id=?", s.cid, mid))
}
