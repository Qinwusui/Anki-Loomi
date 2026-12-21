package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// ChatStars reads the caller's folders after any optimistic update in one pair transaction.
func (d *DB) ChatStars(ctx context.Context, uid string, q store.ChatStar) (store.Rows, error) {
	if q.Couple == "" || utf8.RuneCountInString(q.Tags) > 100 || strings.IndexFunc(q.Tags, unicode.IsControl) >= 0 {
		return nil, store.Bad
	}
	var result store.Rows
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		if p.ID != q.Couple {
			return store.Forbidden
		}
		if q.Message != "" {
			if err = d.changeStar(ctx, t, uid, q); err != nil {
				return err
			}
		}
		rows, err := list(ctx, t, `SELECT s.message,s.owner,s.tags,s.revision,m.seq FROM chat_stars s
  JOIN messages m ON m.id=s.message AND m.couple_id=s.couple WHERE s.couple=? AND s.owner IN ('',?) AND m.recalled_at IS NULL ORDER BY m.seq DESC`, p.ID, uid)
		if err != nil {
			return err
		}
		for _, row := range rows {
			owner := row["owner"].(string)
			tags, err := crypto.Open(d.key, starKey(p.ID, owner, row["message"].(string), row["revision"].(string)), row["tags"].([]byte))
			if err != nil {
				return err
			}
			delete(row, "owner")
			row["tags"], row["shared"] = string(tags), owner == ""
		}
		result = rows
		return nil
	})
	return result, err
}

// starKey prevents a private label from being moved across folders or revisions.
func starKey(pair, owner, message, revision string) string {
	return "star:" + pair + ":" + owner + ":" + message + ":" + revision
}

// changeStar never accepts an owner from the client. Delete/recreate cannot reuse a revision.
func (d *DB) changeStar(ctx context.Context, t *sql.Tx, uid string, q store.ChatStar) error {
	owner := uid
	if q.Shared {
		owner = ""
	}
	var live bool
	var revision string
	if err := t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM messages WHERE couple_id=?1 AND id=?2 AND recalled_at IS NULL),
 coalesce((SELECT revision FROM chat_stars WHERE couple=?1 AND message=?2 AND owner=?3),'')`, q.Couple, q.Message, owner).Scan(&live, &revision); err != nil {
		return err
	}
	if !live || revision != q.Revision {
		return store.Conflict
	}
	if q.Remove {
		if revision == "" {
			return store.Bad
		}
		return exec(ctx, t, "DELETE FROM chat_stars WHERE couple=? AND message=? AND owner=?", q.Couple, q.Message, owner)
	}
	if revision == "" {
		var count int
		if err := t.QueryRowContext(ctx, "SELECT count(*) FROM chat_stars WHERE couple=? AND owner=?", q.Couple, owner).Scan(&count); err != nil {
			return err
		}
		if count >= 500 {
			return store.Conflict
		}
	}
	next := uuid.NewString()
	tags, err := crypto.Seal(d.key, starKey(q.Couple, owner, q.Message, next), []byte(strings.TrimSpace(q.Tags)))
	if err != nil {
		return err
	}
	return exec(ctx, t, `INSERT INTO chat_stars(couple,message,owner,revision,tags) VALUES(?,?,?,?,?)
 ON CONFLICT(couple,owner,message) DO UPDATE SET revision=excluded.revision,tags=excluded.tags`, q.Couple, q.Message, owner, next, tags)
}

// ChatRecalls supplies only tombstones, including old, already-read messages missed while offline.
func (d *DB) ChatRecalls(ctx context.Context, uid, couple string, after int64) (store.Rows, error) {
	if couple == "" || after < 0 {
		return nil, store.Bad
	}
	var rows store.Rows
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := lookup(ctx, t, uid, d.now().Unix())
		if errors.Is(err, sql.ErrNoRows) {
			return store.Forbidden
		}
		if err != nil {
			return err
		}
		if p.ID != couple || (p.Status != "active" && p.Status != "cooling_off") {
			return store.Forbidden
		}
		rows, err = list(ctx, t, "SELECT id,seq,recalled_at FROM messages WHERE couple_id=? AND recalled_at IS NOT NULL AND seq>? ORDER BY seq LIMIT 500", couple, after)
		return err
	})
	return rows, err
}
