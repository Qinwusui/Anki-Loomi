package sqlite

import (
	"context"
	"encoding/json"
	"errors"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// legacyMediaOnly 确保原件和缩略图的读取权限都不能通过旧的资源引用传播。
const legacyMediaOnly = ` AND NOT EXISTS (
 SELECT 1 FROM chat_parts p WHERE p.media_id=media_assets.id OR p.thumb_id=media_assets.id)`

// Download 签发链接和实际下载时均按当时的配对及消息状态重查，旧资源保持原规则。
func (s *scope) Download(ctx context.Context, mid string) (store.Media, error) {
	return s.lookupAsset(ctx, mid, ` AND NOT EXISTS (
 SELECT 1 FROM chat_parts p LEFT JOIN messages m ON m.id=p.message_id
 WHERE (p.media_id=media_assets.id OR p.thumb_id=media_assets.id)
 AND (m.id IS NULL OR m.recalled_at IS NOT NULL OR m.couple_id<>media_assets.couple_id OR NOT EXISTS (SELECT 1 FROM couples WHERE id=m.couple_id AND status='active')))`)
}

// parts 仅加载同一上传者、同一配对和消息的至多九个文件。
func (s *scope) parts(ctx context.Context, client string) (parts map[int]store.Attachment, err error) {
	rows, e := s.t.QueryContext(ctx, `SELECT part_index,p.media_id,coalesce(p.thumb_id,''),p.kind,p.name,p.mime,a.size_bytes,p.duration_ms
 FROM chat_parts p JOIN media_assets a ON a.id=p.media_id
 WHERE p.couple_id=? AND p.sender_id=? AND p.client_msg_id=?`, s.cid, s.uid, client)
	if e != nil {
		return nil, e
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	all := make(map[int]store.Attachment)
	for rows.Next() {
		var index int
		var a store.Attachment
		if e := rows.Scan(&index, &a.MediaID, &a.ThumbID, &a.Kind, &a.Name, &a.Mime, &a.SizeBytes, &a.DurationMS); e != nil {
			return nil, e
		}
		all[index] = a
	}
	return all, rows.Err()
}

// validClient 只接受规范的 UUIDv7，避免与普通聊天使用不同幂等键。
func validClient(client string) bool {
	key, e := uuid.Parse(client)
	return e == nil && key.Version() == 7 && key.Variant() == uuid.RFC4122 && key.String() == client
}

// Stage 在文件流关闭后短事务登记。重传返回首次生成的标识，调用者丢弃重复文件。
func (s *scope) Stage(ctx context.Context, client string, index int, a store.Attachment, thumbSize int64) (store.Attachment, error) {
	if !s.write {
		return a, store.Forbidden
	}
	if !validClient(client) || index < 0 || index > 8 {
		return a, store.Bad
	}
	all, e := s.parts(ctx, client)
	if e != nil {
		return a, e
	}
	old, exists := all[index]
	var blocked bool
	e = s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM chat_cancelled WHERE couple_id=? AND sender_id=? AND client_msg_id=?)
	OR EXISTS(SELECT 1 FROM messages WHERE client_msg_id=? AND (recalled_at IS NOT NULL OR NOT ?))`, s.cid, s.uid, client, client, exists).Scan(&blocked)
	if e != nil {
		return a, e
	}
	if blocked {
		return a, store.Conflict
	}
	if !exists {
		if e = s.checkReserved(ctx, client, false); e != nil {
			return a, e
		}
	}
	if exists {
		if old.Name != a.Name || old.Kind != a.Kind || old.SizeBytes != a.SizeBytes || old.Mime != a.Mime || old.DurationMS != a.DurationMS {
			return a, store.Conflict
		}
		return old, nil
	}
	mime := a.Mime
	if a.Kind == store.File {
		mime = "application/octet-stream"
	}
	if e = s.Attach(ctx, store.Media{ID: a.MediaID, StoragePath: a.MediaID, MimeType: mime, SizeBytes: a.SizeBytes, DurationSec: a.DurationMS / 1000}); e != nil {
		return a, e
	}
	if a.ThumbID != "" {
		if e = s.Attach(ctx, store.Media{ID: a.ThumbID, StoragePath: a.ThumbID, MimeType: "image/jpeg", SizeBytes: thumbSize}); e != nil {
			return a, e
		}
	}
	e = exec(ctx, s.t, `INSERT INTO chat_parts(couple_id,sender_id,client_msg_id,part_index,media_id,thumb_id,kind,name,mime,duration_ms)
 VALUES(?,?,?,?,?,nullif(?,''),?,?,?,?)`, s.cid, s.uid, client, index, a.MediaID, a.ThumbID, a.Kind, a.Name, a.Mime, a.DurationMS)
	return a, e
}

// checkInline 允许混排旧草稿图片，同时禁止通过旧消息引用其他上传任务中的附件。
func (s *scope) checkInline(ctx context.Context, body string, expected map[string]bool) error {
	seen := make(map[string]bool)
	for _, match := range quoteMediaRegex.FindAllStringSubmatch(body, -1) {
		mid := match[1]
		if seen[mid] {
			continue
		}
		seen[mid] = true
		if expected[mid] {
			continue
		}
		if len(seen) > 64 {
			return store.Bad
		}
		if _, e := s.Media(ctx, mid); e != nil {
			return e
		}
	}
	for mid := range expected {
		if !seen[mid] {
			return store.Bad
		}
	}
	return nil
}

// SendAttachments 服务端重建清单并按请求顺序提交。消息行、附件权限与引用快照同事务生效。
func (s *scope) SendAttachments(ctx context.Context, m store.Message, ids []string) (store.Row, bool, error) {
	if !s.write {
		return nil, false, store.Forbidden
	}
	if len(ids) < 1 || len(ids) > 9 || !validClient(m.ClientMsgID) {
		return nil, false, store.Bad
	}
	all, e := s.parts(ctx, m.ClientMsgID)
	if e != nil {
		return nil, false, e
	}
	if len(all) != len(ids) {
		return nil, false, store.Bad
	}
	parts := make([]store.Attachment, len(ids))
	expected := make(map[string]bool, len(ids))
	for i, mid := range ids {
		a, ok := all[i]
		if !ok || a.MediaID != mid {
			return nil, false, store.Bad
		}
		expected[mid] = true
		parts[i] = a
	}
	switch m.MsgType {
	case "voice":
		if len(parts) != 1 || parts[0].Kind != store.File || parts[0].Mime != "audio/mp4" || parts[0].MediaID != m.MediaID {
			return nil, false, store.Bad
		}
		parts[0].Kind = "voice"
	case "image", "video", "file":
		if len(parts) != 1 || m.MediaID != parts[0].MediaID || m.MsgType != string(parts[0].Kind) {
			return nil, false, store.Bad
		}
		if m.MsgType == "file" {
			// 旧客户端没有 file 枚举，使用兼容占位且不暴露可被误解码的原件字段。
			m.MsgType, m.MediaID, m.ContentMD = "markdown", "", "[文件] 请升级恋屿查看附件"
		}
	case "markdown", "quote":
		if m.MediaID != "" {
			return nil, false, store.Bad
		}
		for _, a := range parts {
			if a.Kind != store.Image {
				return nil, false, store.Bad
			}
		}
		if e = s.checkInline(ctx, m.ContentMD, expected); e != nil {
			return nil, false, e
		}
	default:
		return nil, false, store.Bad
	}
	encoded, e := json.Marshal(parts)
	if e != nil {
		return nil, false, e
	}
	row, fresh, e := s.send(ctx, m, string(encoded))
	if e != nil || !fresh {
		return row, fresh, e
	}
	e = change(ctx, s.t, `UPDATE chat_parts SET message_id=? WHERE couple_id=? AND sender_id=? AND client_msg_id=? AND message_id IS NULL`, row["id"], s.cid, s.uid, m.ClientMsgID)
	return row, true, e
}

// CancelAttachments 事务内撤销所有暂存记录并阻止在途上传，文件仅在提交成功后删除。
func (s *scope) CancelAttachments(ctx context.Context, client string) ([]string, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if !validClient(client) {
		return nil, store.Bad
	}
	if e := s.checkReserved(ctx, client, false); e != nil {
		return nil, e
	}
	var committed bool
	e := s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM chat_parts WHERE couple_id=? AND sender_id=? AND client_msg_id=? AND message_id IS NOT NULL)`, s.cid, s.uid, client).Scan(&committed)
	if e != nil {
		return nil, e
	}
	if committed {
		return nil, store.Conflict
	}
	all, e := s.parts(ctx, client)
	if e != nil {
		return nil, e
	}
	if e = exec(ctx, s.t, `INSERT OR IGNORE INTO chat_cancelled VALUES(?,?,?)`, s.cid, s.uid, client); e != nil {
		return nil, e
	}
	if e = exec(ctx, s.t, `DELETE FROM chat_parts WHERE couple_id=? AND sender_id=? AND client_msg_id=?`, s.cid, s.uid, client); e != nil {
		return nil, e
	}
	var paths []string
	for _, a := range all {
		for _, mid := range []string{a.MediaID, a.ThumbID} {
			if mid == "" {
				continue
			}
			if e = change(ctx, s.t, "DELETE FROM media_assets WHERE id=? AND couple_id=? AND uploader_id=?", mid, s.cid, s.uid); e != nil {
				return nil, e
			}
			paths = append(paths, mid)
		}
	}
	return paths, nil
}
