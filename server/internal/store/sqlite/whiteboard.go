package sqlite

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// boardScope also denies history access while cooling off.
type boardScope struct {
	*scope
	partner string
	active  bool
}

// Apply returns only contiguous pages. A replay behind a clear is acknowledged but never appended.
func (s boardScope) Apply(ctx context.Context, q store.BoardRequest) (out store.BoardPage, err error) {
	out = store.BoardPage{Couple: s.cid, Rows: []store.BoardRow{}}
	if !s.active || s.partner == "" || s.partner == s.uid || q.Couple != s.cid || q.Op != nil && !s.write {
		return out, store.Forbidden
	}
	var last int64
	if err = s.t.QueryRowContext(ctx, "SELECT coalesce(max(seq),0) FROM board_ops WHERE couple=?", s.cid).Scan(&last); err != nil {
		return out, err
	}
	if q.After < 0 || q.After > last {
		return out, store.Bad
	}
	if q.Op != nil {
		if !validBoard(*q.Op) {
			return out, store.Bad
		}
		if err = s.appendBoard(ctx, *q.Op, last+1); err != nil {
			return out, err
		}
	}
	rows, err := s.t.QueryContext(ctx, "SELECT seq,id,actor,body FROM board_ops WHERE couple=? AND seq>? ORDER BY seq LIMIT 21", s.cid, q.After)
	if err != nil {
		return out, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		if len(out.Rows) == 20 {
			out.More = true
			break
		}
		var row store.BoardRow
		var id string
		var body []byte
		if err = rows.Scan(&row.Seq, &id, &row.Actor, &body); err != nil {
			return out, err
		}
		raw, e := crypto.Open(s.db.key, s.boardKey(row.Seq, id, row.Actor), body)
		if e != nil {
			return out, e
		}
		if err = json.Unmarshal(raw, &row.Op); err != nil {
			return out, err
		}
		out.Rows = append(out.Rows, row)
	}
	return out, rows.Err()
}

// validBoard prevents hidden payloads in votes and caps renderer work per stroke.
func validBoard(op store.BoardOp) bool {
	validID := func(value string) bool { u, err := uuid.Parse(value); return err == nil && u.String() == value }
	if !validID(op.ID) || !validID(op.Board) || op.Epoch < 0 || op.Base < 0 {
		return false
	}
	if op.Kind != store.BoardCreate && (op.Name != "" || op.Source != "") {
		return false
	}
	if op.Kind != store.BoardDraw && (len(op.Points) > 0 || op.Color != 0 || op.Width != 0) {
		return false
	}
	if op.Kind != store.BoardErase && op.Kind != store.BoardUndo && op.Target != "" {
		return false
	}
	switch op.Kind {
	case store.BoardCreate:
		return op.ID == op.Board && op.Epoch == 0 && strings.TrimSpace(op.Name) != "" && utf8.RuneCountInString(op.Name) <= 40 &&
			((op.Source == "" && op.Base == 0) || (validID(op.Source) && op.Base > 0))
	case store.BoardDraw:
		if op.Base != 0 || op.Width < 1 || op.Width > 32 || op.Color < 0 || op.Color > 5 || len(op.Points) == 0 || len(op.Points) > 2048 {
			return false
		}
		for _, point := range op.Points {
			if point < 0 || point > 1002000 {
				return false
			}
		}
		return true
	case store.BoardErase, store.BoardUndo:
		return validID(op.Target) && op.Base == 0
	case store.BoardAsk, store.BoardClear, store.BoardReject:
		return op.Base > 0
	}
	return false
}

// boardKey binds ciphertext to the pair, actor, request ID and commit position.
func (s boardScope) boardKey(seq int64, id, actor string) string {
	return fmt.Sprintf("board:%s:%d:%s:%s", s.cid, seq, id, actor)
}

// appendBoard resolves exact retries before testing the current revision.
func (s boardScope) appendBoard(ctx context.Context, op store.BoardOp, seq int64) error {
	raw, err := json.Marshal(op)
	if err != nil {
		return err
	}
	var old int64
	var actor string
	var body []byte
	err = s.t.QueryRowContext(ctx, "SELECT seq,actor,body FROM board_ops WHERE couple=? AND id=?", s.cid, op.ID).Scan(&old, &actor, &body)
	if err == nil {
		if actor != s.uid {
			return store.Conflict
		}
		prior, e := crypto.Open(s.db.key, s.boardKey(old, op.ID, actor), body)
		if e != nil {
			return e
		}
		if !bytes.Equal(raw, prior) {
			return store.Conflict
		}
		return nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	if err = s.allowBoard(ctx, op); err != nil {
		return err
	}
	sealed, err := crypto.Seal(s.db.key, s.boardKey(seq, op.ID, s.uid), raw)
	if err != nil {
		return err
	}
	return exec(ctx, s.t, `INSERT INTO board_ops(couple,seq,id,actor,kind,board,source,base,target,body)
 VALUES(?,?,?,?,?,?,?,?,?,?)`, s.cid, seq, op.ID, s.uid, op.Kind, op.Board, op.Source, op.Base, op.Target, sealed)
}

// allowBoard permits concurrent draws in one epoch. A single intervening edit voids an outstanding vote.
func (s boardScope) allowBoard(ctx context.Context, op store.BoardOp) error {
	if op.Kind == store.BoardCreate {
		if op.Source == "" {
			return nil
		}
		var ok bool
		if err := s.t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM board_ops WHERE couple=? AND board=? AND seq=?)", s.cid, op.Source, op.Base).Scan(&ok); err != nil {
			return err
		}
		if !ok {
			return store.Conflict
		}
		return nil
	}
	var version, epoch int64
	var author string
	var kind store.BoardKind
	err := s.t.QueryRowContext(ctx, `SELECT seq,kind,actor,(SELECT coalesce(max(seq),0) FROM board_ops WHERE couple=? AND board=? AND kind='clear')
 FROM board_ops WHERE couple=? AND board=? ORDER BY seq DESC LIMIT 1`, s.cid, op.Board, s.cid, op.Board).Scan(&version, &kind, &author, &epoch)
	if errors.Is(err, sql.ErrNoRows) {
		return store.Conflict
	}
	if err != nil {
		return err
	}
	if epoch != op.Epoch || op.Base != 0 && op.Base != version {
		return store.Conflict
	}
	switch op.Kind {
	case store.BoardDraw:
		return nil
	case store.BoardErase, store.BoardUndo:
		return s.checkStroke(ctx, op, version)
	case store.BoardAsk:
		if kind == store.BoardAsk {
			return store.Conflict
		}
		return nil
	case store.BoardClear, store.BoardReject:
		if kind != store.BoardAsk {
			return store.Conflict
		}
		if op.Kind == store.BoardClear && author != s.partner {
			return store.Forbidden
		}
		return nil
	}
	return store.Bad
}

// checkStroke follows immutable source revisions. Each hop strictly decreases the sequence.
// A copied stroke keeps its original author, even through several generations of boards.
func (s boardScope) checkStroke(ctx context.Context, op store.BoardOp, version int64) error {
	board := op.Board
	for board != "" {
		var removed bool
		err := s.t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM board_ops WHERE couple=? AND board=? AND seq<=?
 AND (kind='clear' OR (target!='' AND target=?)) AND seq>coalesce((SELECT seq FROM board_ops WHERE couple=? AND board=? AND id=?),0))`,
			s.cid, board, version, op.Target, s.cid, board, op.Target).Scan(&removed)
		if err != nil {
			return err
		}
		if removed {
			return store.Conflict
		}
		var actor string
		err = s.t.QueryRowContext(ctx, `SELECT actor FROM board_ops WHERE couple=? AND id=? AND board=? AND kind='draw' AND seq<=?`, s.cid, op.Target, board, version).Scan(&actor)
		if err == nil {
			if op.Kind == store.BoardUndo && actor != s.uid {
				return store.Forbidden
			}
			return nil
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if err = s.t.QueryRowContext(ctx, "SELECT source,base FROM board_ops WHERE couple=? AND id=?", s.cid, board).Scan(&board, &version); err != nil {
			return err
		}
	}
	return store.Conflict
}
