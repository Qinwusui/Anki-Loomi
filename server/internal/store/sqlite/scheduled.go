package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

const scheduleColumns = "SELECT id,due,revision,payload FROM scheduled WHERE couple=? AND author=?"

// openSchedule 将私密正文绑定到配对、发件人和唯一消息键。
func (s *scope) openSchedule(row store.Row) (store.ScheduledChat, error) {
	var v store.ScheduledChat
	key := row["id"].(string)
	raw, e := crypto.Open(s.db.key, "schedule:"+s.cid+":"+s.uid+":"+key, row["payload"].([]byte))
	if e != nil {
		return v, e
	}
	if e = json.Unmarshal(raw, &v); e != nil {
		return v, e
	}
	v.ID, v.Due, v.Revision = key, row["due"].(int64), row["revision"].(int64)
	return v, nil
}

// Schedules 不返回对方的任务，包括时间或数量。
func (s *scope) Schedules(ctx context.Context) ([]store.ScheduledChat, error) {
	rows, e := list(ctx, s.t, scheduleColumns+" ORDER BY due,id", s.cid, s.uid)
	if e != nil {
		return nil, e
	}
	out := make([]store.ScheduledChat, 0, len(rows))
	for _, r := range rows {
		v, e := s.openSchedule(r)
		if e != nil {
			return nil, e
		}
		out = append(out, v)
	}
	return out, nil
}

// ChangeSchedule 删除任务与封锁迟到上传在同一事务，避免取消后又被重试复活。
func (s *scope) ChangeSchedule(ctx context.Context, x store.ScheduleChange) ([]string, error) {
	if !s.write || x.Couple != s.cid {
		return nil, store.Forbidden
	}
	if !validClient(x.ID) || x.Revision < 0 {
		return nil, store.Bad
	}
	if x.Action != "cancel" && (x.Due <= s.now || x.Due > 253402300799) {
		return nil, store.Bad
	}
	switch x.Action {
	case "create":
		if x.Revision != 0 {
			return nil, store.Bad
		}
		var blocked bool
		if e := s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM scheduled WHERE id=?) OR EXISTS(SELECT 1 FROM messages WHERE client_msg_id=?)
 OR EXISTS(SELECT 1 FROM chat_cancelled WHERE couple_id=? AND sender_id=? AND client_msg_id=?)`, x.ID, x.ID, s.cid, s.uid, x.ID).Scan(&blocked); e != nil {
			return nil, e
		}
		if blocked {
			return nil, store.Conflict
		}
		all, e := s.parts(ctx, x.ID)
		if e != nil {
			return nil, e
		}
		switch x.Kind {
		case "text":
			if len(all) != 0 || x.Media != "" || strings.TrimSpace(x.Body) == "" || len(x.Body) > 32000 || quoteMediaRegex.MatchString(x.Body) {
				return nil, store.Bad
			}
		case "image", "voice", "file":
			part, ok := all[0]
			if !ok || len(all) != 1 || part.MediaID != x.Media {
				return nil, store.Bad
			}
			if x.Kind == "voice" {
				if part.Kind != store.File || part.Mime != "audio/mp4" {
					return nil, store.Bad
				}
			} else if x.Kind != string(part.Kind) {
				return nil, store.Bad
			}
			x.Body = part.Name
		default:
			return nil, store.Bad
		}
		raw, e := json.Marshal(store.ScheduledChat{Kind: x.Kind, Body: x.Body, Media: x.Media})
		if e != nil {
			return nil, e
		}
		cipher, e := crypto.Seal(s.db.key, "schedule:"+s.cid+":"+s.uid+":"+x.ID, raw)
		if e != nil {
			return nil, e
		}
		return nil, exec(ctx, s.t, "INSERT INTO scheduled VALUES(?,?,?,?,1,?)", x.ID, s.cid, s.uid, x.Due, cipher)
	case "move", "cancel":
		var rev int64
		e := s.t.QueryRowContext(ctx, "SELECT revision FROM scheduled WHERE id=? AND couple=? AND author=?", x.ID, s.cid, s.uid).Scan(&rev)
		if errors.Is(e, sql.ErrNoRows) {
			// An interrupted handoff may have uploaded a private part without registering a task.
			if x.Action == "cancel" && x.Revision == 0 {
				var sent bool
				if e = s.t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM messages WHERE client_msg_id=?)", x.ID).Scan(&sent); e != nil {
					return nil, e
				}
				if !sent {
					return s.CancelAttachments(ctx, x.ID)
				}
			}
			return nil, store.Conflict
		}
		if e != nil {
			return nil, e
		}
		if rev != x.Revision {
			return nil, store.Conflict
		}
		if x.Action == "move" {
			return nil, change(ctx, s.t, "UPDATE scheduled SET due=?,revision=revision+1 WHERE id=?", x.Due, x.ID)
		}
		if e = change(ctx, s.t, "DELETE FROM scheduled WHERE id=?", x.ID); e != nil {
			return nil, e
		}
		return s.CancelAttachments(ctx, x.ID)
	default:
		return nil, store.Bad
	}
}

// FlushScheduled 事务外只取索引，在写事务内重查有效成员、版本和晚到时间，提交成功后才广播。
func (d *DB) FlushScheduled(ctx context.Context, publish func(store.Pair, string, string, any)) error {
	now := d.now().Unix()
	rows, e := list(ctx, d.db, `SELECT s.id,s.author,s.couple,s.revision FROM scheduled s JOIN couples c ON c.id=s.couple
 WHERE c.status='active' AND s.due BETWEEN ? AND ? ORDER BY s.due LIMIT 100`, now-1800, now)
	if e != nil {
		return e
	}
	var failures error
	for _, r := range rows {
		uid := r["author"].(string)
		var pair store.Pair
		var message store.Row
		var fresh bool
		e = d.Within(ctx, uid, true, func(g store.Group) error {
			pair = g.Pair
			if pair.Status != "active" || pair.ID != r["couple"] {
				return nil
			}
			s := g.Scheduled.(*scope)
			row, err := one(list(ctx, s.t, scheduleColumns+" AND id=? AND revision=? AND due BETWEEN ? AND ?", s.cid, uid, r["id"], r["revision"], s.now-1800, s.now))
			if errors.Is(err, store.Missing) {
				return nil
			}
			if err != nil {
				return err
			}
			v, err := s.openSchedule(row)
			if err != nil {
				return err
			}
			if err = change(ctx, s.t, "DELETE FROM scheduled WHERE id=?", v.ID); err != nil {
				return err
			}
			m := store.Message{ClientMsgID: v.ID, MsgType: v.Kind, MediaID: v.Media}
			if v.Kind == "text" {
				m.ContentMD = v.Body
				message, fresh, err = s.Send(ctx, m)
			} else {
				message, fresh, err = s.SendAttachments(ctx, m, []string{v.Media})
			}
			return err
		})
		if e != nil {
			failures = errors.Join(failures, e)
		} else if fresh {
			publish(pair, uid, "chat.message", message)
		}
	}
	return failures
}

// ClearArchivedParts 归档触发器先销毁任务，后台分批回收失效配对尚未提交的附件。
func (d *DB) ClearArchivedParts(ctx context.Context, remove func(string)) error {
	rows, e := list(ctx, d.db, `SELECT DISTINCT couple_id,sender_id,client_msg_id FROM chat_parts p JOIN couples c ON p.couple_id=c.id WHERE c.status='archived' AND message_id IS NULL LIMIT 100`)
	if e != nil {
		return e
	}
	for _, r := range rows {
		var paths []string
		e = d.tx(ctx, func(t *sql.Tx) error {
			s := scope{db: d, t: t, cid: r["couple_id"].(string), uid: r["sender_id"].(string), write: true}
			var err error
			paths, err = s.CancelAttachments(ctx, r["client_msg_id"].(string))
			return err
		})
		if e != nil {
			return e
		}
		for _, path := range paths {
			remove(path)
		}
	}
	return nil
}

// checkReserved 防止旧发送和附件清理接口抢占仍在计划中的消息。
func (s *scope) checkReserved(ctx context.Context, id string, sending bool) error {
	var reserved bool
	e := s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM scheduled WHERE id=?)
        OR (? AND EXISTS(SELECT 1 FROM chat_cancelled WHERE couple_id=? AND sender_id=? AND client_msg_id=?))`, id, sending, s.cid, s.uid, id).Scan(&reserved)
	if e != nil {
		return e
	}
	if reserved {
		return store.Conflict
	}
	return nil
}
