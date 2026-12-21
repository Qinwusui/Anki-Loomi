package sqlite

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// Notes verifies the requested pairing again under the membership transaction.
func (s *scope) Notes(ctx context.Context, q store.DeskRequest) (store.DeskResult, error) {
	out := store.DeskResult{Couple: s.cid, Rows: []store.DeskNote{}}
	if q.Couple != s.cid {
		return out, store.Forbidden
	}
	if q.Action == store.DeskList || q.Action == store.DeskRotate {
		if q.Before < 0 {
			return out, store.Bad
		}
		limit := 20
		if q.Action == store.DeskRotate {
			limit = 1
		}
		before := q.Before
		if before == 0 {
			before = math.MaxInt64
		}
		err := s.readDesk(ctx, &out, before, limit)
		if err == nil && limit == 1 && q.Before != 0 && len(out.Rows) == 0 {
			err = s.readDesk(ctx, &out, math.MaxInt64, limit)
		}
		return out, err
	}
	if !s.write {
		return out, store.Forbidden
	}
	id, err := uuid.Parse(q.ID)
	if err != nil || id.String() != q.ID {
		return out, store.Bad
	}
	switch q.Action {
	case store.DeskSend:
		return out, s.sendDesk(ctx, q)
	case store.DeskRemove:
		return out, change(ctx, s.t, "UPDATE desk_notes SET active=0 WHERE couple=? AND id=? AND body IS NOT NULL", s.cid, q.ID)
	case store.DeskWithdraw:
		var sender string
		if err := s.t.QueryRowContext(ctx, "SELECT sender FROM desk_notes WHERE couple=? AND id=?", s.cid, q.ID).Scan(&sender); err != nil {
			return out, err
		}
		if sender != s.uid {
			return out, store.Forbidden
		}
		return out, exec(ctx, s.t, "UPDATE desk_notes SET body=NULL,active=0 WHERE couple=? AND id=?", s.cid, q.ID)
	}
	return out, store.Bad
}

// validDesk bounds both the number of lines and the renderer's total work.
func validDesk(body store.DeskBody) bool {
	if len(body.Ink) == 0 {
		return strings.TrimSpace(body.Text) != "" && utf8.RuneCountInString(body.Text) <= 240
	}
	if body.Text != "" || len(body.Ink) > 64 {
		return false
	}
	points := 0
	for _, stroke := range body.Ink {
		points += len(stroke)
		if len(stroke) == 0 || points > 2048 {
			return false
		}
		for _, point := range stroke {
			if point < 0 || point > 1002000 {
				return false
			}
		}
	}
	return true
}

// deskKey binds the ciphertext to the pair, verified author and client ID.
func deskKey(pair, sender, id string) string { return "desk:" + pair + ":" + sender + ":" + id }

// sendDesk compares a replay against the original without overwriting it or restoring a removed note.
func (s *scope) sendDesk(ctx context.Context, q store.DeskRequest) error {
	if !validDesk(q.DeskBody) {
		return store.Bad
	}
	raw, err := json.Marshal(q.DeskBody)
	if err != nil {
		return err
	}
	key := deskKey(s.cid, s.uid, q.ID)
	var sender string
	var existing []byte
	err = s.t.QueryRowContext(ctx, "SELECT sender,body FROM desk_notes WHERE couple=? AND id=?", s.cid, q.ID).Scan(&sender, &existing)
	if err == nil {
		if sender != s.uid || existing == nil {
			return store.Conflict
		}
		old, e := crypto.Open(s.db.key, key, existing)
		if e != nil {
			return e
		}
		if !bytes.Equal(old, raw) {
			return store.Conflict
		}
		return nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	sealed, err := crypto.Seal(s.db.key, key, raw)
	if err != nil {
		return err
	}
	return exec(ctx, s.t, "INSERT INTO desk_notes(couple,id,sender,created,body) VALUES(?,?,?,?,?)", s.cid, q.ID, s.uid, s.now, sealed)
}

// readDesk uses separate covering ranges so older active entries are reachable without an offset scan.
func (s *scope) readDesk(ctx context.Context, out *store.DeskResult, before int64, limit int) (err error) {
	query := "SELECT id,seq,sender,created,active,body FROM desk_notes WHERE couple=? AND seq<? AND body IS NOT NULL"
	if limit == 1 {
		query += " AND active=1"
	}
	rows, err := s.t.QueryContext(ctx, query+" ORDER BY seq DESC LIMIT ?", s.cid, before, limit+1)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		if len(out.Rows) == limit {
			out.More = true
			break
		}
		var n store.DeskNote
		var cipher []byte
		if err := rows.Scan(&n.ID, &n.Seq, &n.Sender, &n.Created, &n.Active, &cipher); err != nil {
			return err
		}
		raw, err := crypto.Open(s.db.key, deskKey(s.cid, n.Sender, n.ID), cipher)
		if err != nil {
			return err
		}
		if err := json.Unmarshal(raw, &n.DeskBody); err != nil {
			return err
		}
		out.Rows = append(out.Rows, n)
	}
	return rows.Err()
}
