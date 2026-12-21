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

// validSlot accepts a wall-clock interval, including midnight and full days.
func validSlot(date, start, end string) bool {
	day, err := time.Parse(time.DateOnly, date)
	if err != nil || day.Year() < 1900 {
		return false
	}
	for _, v := range []string{start, end} {
		if _, err = time.Parse("15:04", v); err != nil || len(v) != 5 {
			return false
		}
	}
	return true
}

// matchesDay mirrors the client's monthly clamp and rotation anchor.
func matchesDay(p store.Plan, first, day time.Time) bool {
	if day.Before(first) {
		return false
	}
	switch p.Rhythm {
	case "Once":
		return first.Equal(day)
	case "Weekly":
		return first.Weekday() == day.Weekday()
	case "Weekdays":
		return day.Weekday() != time.Saturday && day.Weekday() != time.Sunday
	case "Monthly":
		return day.Day() == min(first.Day(), time.Date(day.Year(), day.Month()+1, 0, 0, 0, 0, 0, time.UTC).Day())
	case "Rotation":
		return p.Rotation[((day.Unix()-first.Unix())/86400)%int64(len(p.Rotation))] == '1'
	}
	return false
}

// validPlan rejects invalid anchors rather than silently deleting exceptions.
func validPlan(p *store.Plan) bool {
	if p == nil || p.Title == "" || strings.TrimSpace(p.Title) != p.Title || len(utf16.Encode([]rune(p.Title))) > 80 ||
		strings.IndexFunc(p.Title, unicode.IsControl) >= 0 || !validSlot(p.Date, p.Start, p.End) || len(p.Changes) > 366 || p.Zone == "" || p.Zone == "Local" {
		return false
	}
	if _, err := time.LoadLocation(p.Zone); err != nil {
		return false
	}
	if p.Kind == "" {
		p.Kind = "Event"
	}
	if p.Rhythm == "" {
		p.Rhythm = "Once"
	}
	if p.Kind != "Event" && p.Kind != "Leave" && p.Kind != "Shift" {
		return false
	}
	switch p.Rhythm {
	case "Once", "Weekly", "Weekdays", "Monthly":
		if p.Rotation != "" {
			return false
		}
	case "Rotation":
		if len(p.Rotation) > 90 || !strings.Contains(p.Rotation, "1") || strings.Trim(p.Rotation, "01") != "" {
			return false
		}
	default:
		return false
	}
	first, err := time.Parse(time.DateOnly, p.Date)
	if err != nil {
		return false
	}
	if len(p.Changes) == 0 {
		p.Changes = nil
	}
	seen := map[string]bool{}
	for _, c := range p.Changes {
		day, err := time.Parse(time.DateOnly, c.Anchor)
		if err != nil || seen[c.Anchor] || !matchesDay(*p, first, day) {
			return false
		}
		seen[c.Anchor] = true
		if c.Date == "" {
			if c.Start != "" || c.End != "" {
				return false
			}
		} else if !validSlot(c.Date, c.Start, c.End) {
			return false
		}
	}
	return true
}

func (s *scope) openPlan(v *store.CalendarItem, payload []byte) error {
	raw, err := crypto.Open(s.db.key, "calendar:"+s.cid+":"+v.Owner+":"+v.ID, payload)
	if err != nil {
		return fmt.Errorf("open calendar item: %w", err)
	}
	return json.Unmarshal(raw, &v.Plan)
}

// readCalendar never decrypts the partner's private plans.
func (s *scope) readCalendar(ctx context.Context) (book store.CalendarBook, err error) {
	book = store.CalendarBook{Couple: s.cid, Items: []store.CalendarItem{}}
	rows, err := s.t.QueryContext(ctx, `SELECT id,owner,revision,status,payload FROM calendar_plans
     WHERE couple=? AND status!='Deleted' AND (owner=? OR status IN ('Pending','Accepted')) ORDER BY id`, s.cid, s.uid)
	if err != nil {
		return book, fmt.Errorf("read calendar: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var v store.CalendarItem
		var data []byte
		if err = rows.Scan(&v.ID, &v.Owner, &v.Revision, &v.Status, &data); err != nil {
			return book, err
		}
		if err = s.openPlan(&v, data); err != nil {
			return book, err
		}
		book.Items = append(book.Items, v)
	}
	return book, rows.Err()
}

// changeCalendar checks the actor before comparing versions. A pending or accepted
// plan is frozen until withdrawn so a later edit cannot bypass the recipient.
func (s *scope) changeCalendar(ctx context.Context, in *store.CalendarChange) (bool, error) {
	if !s.write {
		return false, store.Forbidden
	}
	if in.Couple != s.cid {
		return false, store.Conflict
	}
	id, err := uuid.Parse(in.ID)
	if err != nil || id.String() != in.ID || in.Revision < 0 {
		return false, store.Bad
	}
	creating := in.Revision == 0 && (in.Action == "Save" || in.Action == "Invite")
	if creating || in.Action == "Save" {
		if !validPlan(in.Plan) {
			return false, store.Bad
		}
	} else if in.Plan != nil {
		return false, store.Bad
	}
	v := store.CalendarItem{ID: in.ID}
	var data []byte
	var last string
	err = s.t.QueryRowContext(ctx, "SELECT owner,revision,status,payload,last_action FROM calendar_plans WHERE couple=? AND id=?", s.cid, v.ID).Scan(&v.Owner, &v.Revision, &v.Status, &data, &last)
	if errors.Is(err, sql.ErrNoRows) {
		if !creating {
			return false, store.Conflict
		}
		v.Owner = s.uid
		v.Status = "Private"
	} else if err != nil {
		return false, fmt.Errorf("load plan: %w", err)
	}
	recipient := in.Action == "Accept" || in.Action == "Decline"
	if recipient == (v.Owner == s.uid) {
		return false, store.Forbidden
	}
	if v.Revision != in.Revision {
		if v.Revision-1 != in.Revision || last != in.Action {
			return false, store.Conflict
		}
		if in.Plan != nil {
			if err = s.openPlan(&v, data); err != nil {
				return false, err
			}
			if !reflect.DeepEqual(v.Plan, *in.Plan) {
				return false, store.Conflict
			}
		}
		return false, nil
	}
	if v.Status == "Deleted" {
		return false, store.Conflict
	}
	switch in.Action {
	case "Save", "Invite":
		if v.Status == "Pending" || v.Status == "Accepted" {
			return false, store.Conflict
		}
		v.Status = "Private"
		if in.Action == "Invite" {
			v.Status = "Pending"
		}
	case "Accept", "Decline":
		if v.Status != "Pending" && (in.Action != "Decline" || v.Status != "Accepted") {
			return false, store.Forbidden
		}
		v.Status = "Accepted"
		if in.Action == "Decline" {
			v.Status = "Declined"
		}
	case "Withdraw":
		if v.Status != "Pending" && v.Status != "Accepted" {
			return false, store.Conflict
		}
		v.Status = "Private"
	case "Delete":
		v.Status = "Deleted"
		data = nil
	default:
		return false, store.Bad
	}
	if in.Plan != nil {
		raw, e := json.Marshal(in.Plan)
		if e != nil {
			return false, e
		}
		data, e = crypto.Seal(s.db.key, "calendar:"+s.cid+":"+v.Owner+":"+v.ID, raw)
		if e != nil {
			return false, fmt.Errorf("seal calendar item: %w", e)
		}
	}
	err = exec(ctx, s.t, `INSERT INTO calendar_plans(couple,id,owner,revision,status,payload,last_action)
    VALUES(?,?,?,?,?,?,?) ON CONFLICT(couple,id) DO UPDATE SET revision=excluded.revision,
    status=excluded.status,payload=excluded.payload,last_action=excluded.last_action`, s.cid, v.ID, v.Owner, v.Revision+1, v.Status, data, in.Action)
	return err == nil, err
}

// Calendar commits a single optimistic change and returns only the actor's visible book.
func (s *scope) Calendar(ctx context.Context, in *store.CalendarChange) (store.CalendarBook, bool, error) {
	var changed bool
	var err error
	if in != nil {
		changed, err = s.changeCalendar(ctx, in)
		if err != nil {
			return store.CalendarBook{}, false, err
		}
	}
	book, err := s.readCalendar(ctx)
	return book, changed, err
}
