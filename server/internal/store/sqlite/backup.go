package sqlite

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/store"
)

// UnusedDrafts checks primary keys even when deletion or withdrawal has cleared the payload.
// Private events and notes must not provide a way to test the partner's private identifiers.
func (s *scope) UnusedDrafts(ctx context.Context, kind string, ids []string) (unused []string, err error) {
	if len(ids) == 0 || len(ids) > 256 {
		return nil, store.Bad
	}
	raw, err := json.Marshal(ids)
	if err != nil {
		return nil, fmt.Errorf("encode draft candidates: %w", err)
	}
	args := []any{string(raw), s.cid}
	var query string
	switch kind {
	case "calendar":
		query = `SELECT value FROM json_each(?) AS draft WHERE NOT EXISTS
            (SELECT 1 FROM calendar_plans WHERE couple=? AND id=draft.value AND owner=?)`
		args = append(args, s.uid)
	case "desk":
		query = `SELECT value FROM json_each(?) AS draft WHERE NOT EXISTS
            (SELECT 1 FROM desk_notes WHERE couple=? AND id=draft.value AND sender=?)`
		args = append(args, s.uid)
	case "todos":
		query = `SELECT value FROM json_each(?) AS draft WHERE NOT EXISTS
            (SELECT 1 FROM todos WHERE couple=? AND id=draft.value)`
	case "chores":
		query = `SELECT value FROM json_each(?) AS draft WHERE NOT EXISTS
            (SELECT 1 FROM chores WHERE couple=? AND id=draft.value)`
	default:
		return nil, store.Bad
	}
	rows, err := s.t.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, fmt.Errorf("check draft history: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	unused = make([]string, 0, len(ids))
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			return nil, fmt.Errorf("read draft history: %w", err)
		}
		unused = append(unused, id)
	}
	if err = rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate draft history: %w", err)
	}
	return unused, nil
}
