package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// validTodo follows the same wall time and title limits as the mobile client.
func validTodo(t *store.Todo) bool {
	title := func(v string) bool {
		return v != "" && strings.TrimSpace(v) == v && strings.IndexFunc(v, unicode.IsControl) < 0 && len(utf16.Encode([]rune(v))) <= 80
	}
	if t == nil || !title(t.Title) || len(t.Steps) > 50 {
		return false
	}
	for _, step := range t.Steps {
		if !title(step.Title) {
			return false
		}
	}
	if t.Shopping != nil && (!validProduct(t.Shopping) || t.Date != "" || len(t.Steps) != 0) {
		return false
	}
	if len(t.Steps) == 0 {
		t.Steps = nil
	}
	if t.Repeat == "Once" {
		t.Repeat = ""
	}
	if t.Date == "" {
		return t.Time == "" && t.Zone == "" && t.Repeat == "" && t.Anchor == 0
	}
	if !validSlot(t.Date, t.Time, t.Time) || t.Zone == "" || t.Zone == "Local" {
		return false
	}
	if _, err := time.LoadLocation(t.Zone); err != nil {
		return false
	}
	switch t.Repeat {
	case "", "Weekdays", "Weekly":
		return t.Anchor == 0
	case "Monthly":
		return t.Anchor >= 0 && t.Anchor <= 31
	}
	return false
}

// openTodo authenticates the pair, row and revision as well as all editable fields.
func (s *scope) openTodo(id string, rev int64, data []byte) (store.TodoItem, error) {
	var item store.TodoItem
	raw, err := crypto.Open(s.db.key, fmt.Sprintf("todos:%s:%s:%d", s.cid, id, rev), data)
	if err != nil {
		return item, fmt.Errorf("open todo: %w", err)
	}
	err = json.Unmarshal(raw, &item)
	return item, err
}

// applyTodo guards the assignment separately from the editable checklist.
func (s *scope) applyTodo(v *store.TodoItem, in *store.TodoChange) error {
	if v.Order != "" && in.Action != "Delete" {
		return store.Conflict
	}
	if in.Action == "Save" {
		if v.Task.Title != "" && (v.Task.Shopping == nil) != (in.Task.Shopping == nil) {
			return store.Conflict
		}
		if in.Task.Shopping != nil && in.Task.Done {
			return store.Bad
		}
	}
	switch in.Action {
	case "Save":
		v.Task = *in.Task
		// A revised proposal needs a new invitation.
		v.RequestedBy = ""
	case "Assign", "Claim":
		if v.Task.Done || v.Assignee != "" || v.RequestedBy != "" {
			return store.Conflict
		}
		if in.Action == "Claim" {
			v.Assignee = s.uid
		} else {
			v.RequestedBy = s.uid
		}
	case "Accept", "Decline":
		if v.RequestedBy == "" || v.RequestedBy == s.uid {
			return store.Forbidden
		}
		v.RequestedBy = ""
		if in.Action == "Accept" {
			v.Assignee = s.uid
		}
	case "Cancel":
		if v.RequestedBy != s.uid {
			return store.Forbidden
		}
		v.RequestedBy = ""
	case "Release":
		if v.Assignee != s.uid {
			return store.Forbidden
		}
		v.Assignee = ""
	case "Delete":
		if v.Owner != s.uid {
			return store.Forbidden
		}
	default:
		return store.Bad
	}
	return nil
}

// changeTodo rejects stale versions, except an exact replay by the last writer.
func (s *scope) changeTodo(ctx context.Context, in *store.TodoChange) (bool, error) {
	if !s.write {
		return false, store.Forbidden
	}
	if in.Couple != s.cid {
		return false, store.Conflict
	}
	id, err := uuid.Parse(in.ID)
	if err != nil || id.String() != in.ID || in.Revision < 0 ||
		(in.Action == "Save" && !validTodo(in.Task)) || (in.Action != "Save" && in.Task != nil) {
		return false, store.Bad
	}
	var payload []byte
	var actor, action string
	var rev int64
	v := store.TodoItem{ID: in.ID, Owner: s.uid}
	err = s.t.QueryRowContext(ctx, "SELECT revision,payload,last_actor,last_action FROM todos WHERE couple=? AND id=?", s.cid, in.ID).Scan(&rev, &payload, &actor, &action)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		if in.Revision != 0 || in.Action != "Save" {
			return false, store.Conflict
		}
	case err != nil:
		return false, fmt.Errorf("load todo: %w", err)
	case payload == nil:
		if in.Revision == rev-1 && actor == s.uid && in.Action == "Delete" {
			return false, nil
		}
		return false, store.Conflict
	default:
		v, err = s.openTodo(in.ID, rev, payload)
		if err != nil {
			return false, err
		}
		if rev != in.Revision {
			if in.Revision == rev-1 && actor == s.uid && action == in.Action && (in.Task == nil || reflect.DeepEqual(v.Task, *in.Task)) {
				return false, nil
			}
			return false, store.Conflict
		}
	}
	if err = s.applyTodo(&v, in); err != nil {
		return false, err
	}
	return s.storeTodo(ctx, v, rev+1, in.Action)
}

// storeTodo writes an authenticated version, including the buyer's immutable receipt.
func (s *scope) storeTodo(ctx context.Context, v store.TodoItem, revision int64, action string) (bool, error) {
	v.Revision = revision
	var payload []byte
	var err error
	if action != "Delete" {
		raw, e := json.Marshal(v)
		if e != nil {
			return false, e
		}
		payload, e = crypto.Seal(s.db.key, fmt.Sprintf("todos:%s:%s:%d", s.cid, v.ID, v.Revision), raw)
		if e != nil {
			return false, fmt.Errorf("seal todo: %w", e)
		}
	}
	err = exec(ctx, s.t, `INSERT INTO todos(couple,id,revision,payload,last_actor,last_action) VALUES(?,?,?,?,?,?)
 ON CONFLICT(couple,id) DO UPDATE SET revision=excluded.revision,payload=excluded.payload,
 last_actor=excluded.last_actor,last_action=excluded.last_action`, s.cid, v.ID, v.Revision, payload, s.uid, action)
	return err == nil, err
}

// Todos resolves the current pair after each write. Events carry no task data.
func (s *scope) Todos(ctx context.Context, in *store.TodoChange) (book store.TodoBook, changed bool, err error) {
	book = store.TodoBook{Couple: s.cid, Items: []store.TodoItem{}, Shopping: true, Recoverable: true}
	if in != nil && in.Action == "ResolveCheckout" {
		err = s.resolveCheckout(ctx, in, &book)
		return book, false, err
	}
	if in != nil && in.Action == "Checkout" {
		book.Posted, err = s.checkout(ctx, in)
		if err != nil {
			return book, false, err
		}
		changed = true
	} else if in != nil {
		if in.Checkout != nil {
			return book, false, store.Bad
		}
		changed, err = s.changeTodo(ctx, in)
		if err != nil {
			return book, false, err
		}
	}

	rows, err := s.t.QueryContext(ctx, "SELECT id,revision,payload FROM todos WHERE couple=? AND payload IS NOT NULL ORDER BY id", s.cid)
	if err != nil {
		return book, false, fmt.Errorf("read todos: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var id string
		var rev int64
		var payload []byte
		if err = rows.Scan(&id, &rev, &payload); err != nil {
			return book, false, err
		}
		item, e := s.openTodo(id, rev, payload)
		if e != nil {
			return book, false, e
		}
		book.Items = append(book.Items, item)
	}
	if err = rows.Err(); err != nil {
		return book, false, err
	}
	return book, changed, s.filterReceipts(ctx, book.Items)
}
