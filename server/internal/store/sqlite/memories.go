package sqlite

import (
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

// memoryScope excludes inactive pairs even for reads.
type memoryScope struct {
	*scope
	partner string
	active  bool
}

// Apply serializes proposal, peer confirmation and either member's withdrawal with membership.
func (s memoryScope) Apply(ctx context.Context, q store.MemoryRequest) (store.MemoryPage, error) {
	page := store.MemoryPage{Couple: s.cid, Viewer: s.uid, Shared: []store.SharedMemory{}, Suggestions: []store.MemorySuggestion{}}
	if !s.active || s.partner == "" || s.partner == s.uid || s.cid != q.Couple {
		return page, store.Forbidden
	}
	if (q.Action == store.MemoryPropose) != (q.Value != nil) || q.Action != store.MemoryList && uuid.Validate(q.ID) != nil {
		return page, store.Bad
	}
	var err error
	switch q.Action {
	case store.MemoryList:
		if q.ID != "" {
			return page, store.Bad
		}
		page.Suggestions, err = s.suggestions(ctx, "")
	case store.MemoryVerify:
		page.Suggestions, err = s.suggestions(ctx, q.ID)
		return page, err
	case store.MemoryPropose, store.MemoryAccept, store.MemoryRevoke:
		if !s.write {
			return page, store.Forbidden
		}
		err = s.applyShared(ctx, q)
	default:
		return page, store.Bad
	}
	if err != nil {
		return page, err
	}
	page.Shared, err = s.shared(ctx)
	return page, err
}

func (s memoryScope) memoryKey(id, author string) string {
	return "memory:" + s.cid + ":" + id + ":" + author
}

// applyShared clears the payload but never reuses an id. Delayed retries cannot resurrect it.
func (s memoryScope) applyShared(ctx context.Context, q store.MemoryRequest) error {
	var result sql.Result
	var err error
	switch q.Action {
	case store.MemoryPropose:
		v := q.Value
		switch v.Kind {
		case "Preference", "Avoid", "Date", "Promise", "Health":
		default:
			return store.Bad
		}
		if strings.TrimSpace(v.Text) == "" || utf8.RuneCountInString(v.Text) > 200 || v.Until != 0 && (v.Until <= s.now || v.Until > 253402300799) {
			return store.Bad
		}
		raw, e := json.Marshal(v)
		if e != nil {
			return fmt.Errorf("encode shared memory: %w", e)
		}
		sealed, e := crypto.Seal(s.db.key, s.memoryKey(q.ID, s.uid), raw)
		if e != nil {
			return fmt.Errorf("seal shared memory: %w", e)
		}
		result, err = s.t.ExecContext(ctx, `INSERT INTO shared_memories(couple,id,author,expires,body) VALUES(?,?,?,?,?)
 ON CONFLICT(couple,id) DO NOTHING`, s.cid, q.ID, s.uid, v.Until, sealed)
	case store.MemoryAccept:
		result, err = s.t.ExecContext(ctx, `UPDATE shared_memories SET accepted=1 WHERE couple=? AND id=? AND author=? AND accepted=0 AND body IS NOT NULL AND (expires=0 OR expires>?)`, s.cid, q.ID, s.partner, s.now)
	case store.MemoryRevoke:
		result, err = s.t.ExecContext(ctx, `UPDATE shared_memories SET body=NULL,expires=0,accepted=0,author=NULL WHERE couple=? AND id=? AND body IS NOT NULL`, s.cid, q.ID)
	default:
		return store.Bad
	}
	if err != nil {
		return fmt.Errorf("change shared memory: %w", err)
	}
	n, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("check shared change: %w", err)
	}
	if n != 1 {
		return store.Conflict
	}
	return nil
}

// shared returns only live copies. Expired content is never offered for acceptance.
func (s memoryScope) shared(ctx context.Context) (out []store.SharedMemory, err error) {
	out = []store.SharedMemory{}
	// Destroy expired payloads lazily, retaining the same replay barrier as revocation.
	if err = exec(ctx, s.t, `UPDATE shared_memories SET body=NULL,expires=0,accepted=0,author=NULL
 WHERE couple=? AND expires>0 AND expires<=?`, s.cid, s.now); err != nil {
		return nil, fmt.Errorf("expire shared memories: %w", err)
	}
	rows, err := s.t.QueryContext(ctx, `SELECT id,author,accepted,body FROM shared_memories WHERE couple=? AND body IS NOT NULL AND (expires=0 OR expires>?) ORDER BY rowid DESC`, s.cid, s.now)
	if err != nil {
		return nil, fmt.Errorf("read shared memories: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var row store.SharedMemory
		var author string
		var body []byte
		if err = rows.Scan(&row.ID, &author, &row.Accepted, &body); err != nil {
			return nil, fmt.Errorf("read shared memory: %w", err)
		}
		raw, e := crypto.Open(s.db.key, s.memoryKey(row.ID, author), body)
		if e != nil {
			return nil, fmt.Errorf("open shared memory: %w", e)
		}
		if e = json.Unmarshal(raw, &row.Value); e != nil {
			return nil, fmt.Errorf("decode shared memory: %w", e)
		}
		row.Mine = author == s.uid
		out = append(out, row)
	}
	return out, rows.Err()
}
