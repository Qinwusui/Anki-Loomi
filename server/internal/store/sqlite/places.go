package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"unicode"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// applyPlace requires the operator's explicit approval of the latest version.
func (s *scope) applyPlace(ctx context.Context, x store.PlaceChange) error {
	if !s.write || x.Couple != s.cid {
		return store.Forbidden
	}
	if strings.TrimSpace(x.Label) != x.Label || utf8.RuneCountInString(x.Label) > 48 || strings.IndexFunc(x.Label, unicode.IsControl) >= 0 {
		return store.Bad
	}
	var actor, kind string
	var rev int64
	err := s.t.QueryRowContext(ctx, `SELECT t.operator_id,t.tx_type,coalesce(p.revision,0)
 FROM finance_transactions t LEFT JOIN finance_places p ON p.tx=t.id AND p.couple=t.couple_id
 WHERE t.id=? AND t.couple_id=?`, x.Transaction, s.cid).Scan(&actor, &kind, &rev)
	if errors.Is(err, sql.ErrNoRows) {
		return store.Conflict
	}
	if err != nil {
		return fmt.Errorf("resolve expense: %w", err)
	}
	if actor != s.uid {
		return store.Forbidden
	}
	if kind != "expense" {
		return store.Bad
	}
	if x.Revision != rev || rev == 0 && x.Label == "" {
		return store.Conflict
	}
	var payload []byte
	if x.Label != "" {
		payload, err = crypto.Seal(s.db.key, "place:"+s.cid+":"+x.Transaction, []byte(x.Label))
		if err != nil {
			return fmt.Errorf("seal place: %w", err)
		}
	}
	return exec(ctx, s.t, `INSERT INTO finance_places(couple,tx,revision,payload) VALUES(?,?,?,?)
 ON CONFLICT(tx) DO UPDATE SET revision=excluded.revision,payload=excluded.payload`, s.cid, x.Transaction, rev+1, payload)
}

// Places changes and reads in one pair transaction. Cleared rows carry only a revision.
func (s *scope) Places(ctx context.Context, x *store.PlaceChange) (book store.PlaceBook, changed bool, err error) {
	if x != nil {
		if err = s.applyPlace(ctx, *x); err != nil {
			return book, false, err
		}
	}
	book = store.PlaceBook{Couple: s.cid, Items: []store.PlaceChange{}}
	rows, err := s.t.QueryContext(ctx, "SELECT tx,revision,payload FROM finance_places WHERE couple=?", s.cid)
	if err != nil {
		return book, false, fmt.Errorf("list places: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		item := store.PlaceChange{Couple: s.cid}
		var payload []byte
		if err = rows.Scan(&item.Transaction, &item.Revision, &payload); err != nil {
			return book, false, err
		}
		if len(payload) > 0 {
			plain, e := crypto.Open(s.db.key, "place:"+s.cid+":"+item.Transaction, payload)
			if e != nil {
				return book, false, fmt.Errorf("read place: %w", e)
			}
			item.Label = string(plain)
		}
		book.Items = append(book.Items, item)
	}
	return book, x != nil, rows.Err()
}
