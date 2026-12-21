package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// lineScope comes exclusively from an authenticated membership transaction.
type lineScope struct {
	*scope
	partner string
	active  bool
}

// lineRecord stores the first player's identity inside the encrypted payload.
// The derived First flag is refreshed on every load for the actual caller.
type lineRecord struct {
	Owner string
	Round store.LineRound
}
type lineTable struct {
	Current, Previous *lineRecord
}

// load binds ciphertext to the active pair and the exact decision revision.
func (s lineScope) load(ctx context.Context) (int64, lineTable, error) {
	var revision int64
	var payload []byte
	var table lineTable
	err := s.t.QueryRowContext(ctx, "SELECT revision,payload FROM pair_lines WHERE couple=?", s.cid).Scan(&revision, &payload)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, table, nil
	}
	if err != nil {
		return 0, table, fmt.Errorf("load lines: %w", err)
	}
	raw, err := crypto.Open(s.db.key, fmt.Sprintf("lines:%s:%d", s.cid, revision), payload)
	if err != nil {
		return 0, table, fmt.Errorf("open lines: %w", err)
	}
	if err = json.Unmarshal(raw, &table); err != nil {
		return 0, table, fmt.Errorf("decode lines: %w", err)
	}
	for _, record := range []*lineRecord{table.Current, table.Previous} {
		if record != nil {
			if record.Owner != s.uid && record.Owner != s.partner {
				return 0, table, store.Forbidden
			}
			record.Round.First = record.Owner == s.uid
		}
	}
	return revision, table, nil
}

// save replaces the bounded history. No pending event contains a move.
func (s lineScope) save(ctx context.Context, rev int64, table lineTable) error {
	raw, err := json.Marshal(table)
	if err != nil {
		return fmt.Errorf("encode lines: %w", err)
	}
	payload, err := crypto.Seal(s.db.key, fmt.Sprintf("lines:%s:%d", s.cid, rev), raw)
	if err != nil {
		return fmt.Errorf("seal lines: %w", err)
	}
	return exec(ctx, s.t, `INSERT INTO pair_lines(couple,revision,payload) VALUES(?,?,?)
      ON CONFLICT(couple) DO UPDATE SET revision=excluded.revision,payload=excluded.payload`, s.cid, rev, payload)
}

// invite preserves the most recent completed game through repeated declines.
func (t *lineTable) invite(uid string, q store.LineRequest) error {
	if q.ID != "" || q.Cell != nil || (q.Kind != store.LineFive && q.Kind != store.LineThree) ||
		(q.Mode != store.LineLive && q.Mode != store.LineAsync) {
		return store.Bad
	}
	if t.Current != nil {
		switch t.Current.Round.Phase {
		case store.LinePlaying, store.LineInvited:
			return store.Conflict
		case store.LineFirstWon, store.LineSecondWon, store.LineDraw, store.LineFirstResigned, store.LineSecondResigned:
			t.Previous = t.Current
		case store.LineClosed:
		default:
			return store.Bad
		}
	}
	t.Current = &lineRecord{Owner: uid, Round: store.LineRound{
		ID: uuid.NewString(), Kind: q.Kind, Mode: q.Mode, Phase: store.LineInvited, First: true, Moves: []int{},
	}}
	return nil
}

// Play serializes turn validation and persistence with pairing and unbinding.
func (s lineScope) Play(ctx context.Context, q store.LineRequest) (store.LineBook, error) {
	var out store.LineBook
	if !s.active || s.cid != q.Couple || s.partner == "" || s.partner == s.uid || (!s.write && q.Action != store.LineRead) {
		return out, store.Forbidden
	}
	if q.Action == store.LineRead && q != (store.LineRequest{Couple: s.cid, Action: store.LineRead}) {
		return out, store.Bad
	}
	revision, table, err := s.load(ctx)
	if err != nil {
		return out, err
	}
	if q.Action != store.LineRead {
		if q.Revision != revision {
			return out, store.Conflict
		}
		if q.Action == store.LineInvite {
			err = table.invite(s.uid, q)
		} else {
			if table.Current == nil || q.ID != table.Current.Round.ID {
				return out, store.Conflict
			}
			err = table.Current.Round.Apply(q)
		}
		if err != nil {
			return out, err
		}
		revision++
		if err = s.save(ctx, revision, table); err != nil {
			return out, err
		}
	}
	out = store.LineBook{Couple: s.cid, Viewer: s.uid, Revision: revision}
	if table.Current != nil {
		out.Round = &table.Current.Round
	}
	if table.Previous != nil {
		out.Previous = &table.Previous.Round
	}
	return out, nil
}
