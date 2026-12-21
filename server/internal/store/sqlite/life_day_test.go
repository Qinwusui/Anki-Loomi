package sqlite

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// dayBook includes both sides of Beijing midnight, newer messages and an excluded card.
func dayBook(t *testing.T) (*DB, life.Request) {
	t.Helper()
	d, _ := book(t)
	ctx := t.Context()
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	stamp := time.Date(2020, 2, 28, 16, 0, 0, 0, time.UTC).Unix()
	_, e = d.db.ExecContext(ctx, `
 INSERT INTO user_sessions(id,user_id,device_id,refresh_token_hash,expires_at) VALUES('day','a','day','stub',?1);
 INSERT INTO footprints VALUES('place',?2,'a','park',25,121,?3);
 INSERT INTO media_assets(id,couple_id,mime_type,storage_path) VALUES('pic',?2,'image/jpeg','path');
 INSERT INTO plaza_albums(id,couple_id,name,created_by,created_at) VALUES('summer',?2,'旅行','a',1);
 INSERT INTO plaza_album_photos(id,album_id,couple_id,media_id,caption,uploader_id,created_at) VALUES('ph','summer',?2,'pic','sea','a',?3);
 INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at) VALUES
 ('first',?2,'b','c1',1,'text','hello',?3),
 ('before',?2,'b','c2',2,'text','too early',?3-1),
 ('last',?2,'a','c3',3,'markdown','goodnight',?3+86399),
 ('after',?2,'a','c4',4,'text','too late',?3+86400),
 ('recalled',?2,'a','c5',5,'text','hidden',?3),
 ('bot',?2,'a','c6',6,'text','card',?3),
 ('reply',?2,'b','c7',7,'text','detached',?3),
 ('generated',?2,'a','c8',8,'text','generated',?3);
 UPDATE messages SET quote_msg_id='recalled' WHERE id='reply';
 UPDATE messages SET bot_key='key' WHERE id='generated';
 UPDATE messages SET recalled_at=1 WHERE id='recalled';
 UPDATE messages SET bot_card='{}' WHERE id='bot';
 WITH RECURSIVE n(x) AS(VALUES(10) UNION ALL SELECT x+1 FROM n WHERE x<125)
 INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at)
 SELECT 'n'||x,?2,'a','n'||x,x,'text','this year',?4 FROM n;`, d.now().Add(time.Hour).Unix(), p.ID, stamp, time.Date(2024, 2, 29, 1, 0, 0, 0, time.UTC).Unix())
	must(t, e)
	return d, life.Request{Action: "on_day", Feature: life.Memoir, OnDay: &life.OnDay{Date: "2024-02-29", Pair: p.ID}, Session: "day"}
}

// TestOnDayScope exercises the old-index limit, no model on browse and signed consent.
func TestOnDayScope(t *testing.T) {
	d, q := dayBook(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	s := run("a", q)
	want := map[string]bool{"first": true, "last": true, "place": true, "pic": true}
	for _, x := range s.Sources {
		if !want[x.ID] || x.At == 0 {
			t.Fatalf("unexpected item %s", x.ID)
		}
		delete(want, x.ID)
	}
	if len(want) != 0 || len(s.Drafts) != 0 || s.Token != "" || m.calls != 0 {
		t.Fatal("incorrect timeline")
	}
	q.Action = "preview"
	for _, ids := range [][]string{nil, {"before"}, {"recalled"}, {"bot"}, {"n10"}, {"place", "place"}, {"pic"}} {
		q.IDs = ids
		if run("a", q).Token != "" {
			t.Fatal("invalid selection")
		}
	}
	q.IDs = []string{"first", "pic", "place"}
	q.AlbumImages = []string{"masked"}
	s = run("a", q)
	if s.Token == "" || !strings.Contains(s.Preview, "hello") || strings.Contains(s.Preview, "goodnight") || m.calls != 0 {
		t.Fatal("preview selection")
	}
	q.Action = "confirm"
	q.Token = s.Token
	q.IDs = []string{"first"}
	q.AlbumImages = nil
	if got := run("a", q); got.Message == "" || !got.Rejected || m.calls != 0 {
		t.Fatal("changed material")
	}
	q.IDs = []string{"first", "pic", "place"}
	q.AlbumImages = []string{"masked"}
	s = run("a", q)
	if m.calls != 1 || len(s.Tasks) != 1 || !strings.Contains(m.seen, "park") || strings.Contains(m.seen, "121") {
		t.Fatal("generation")
	}
	run("a", q)
	if m.calls != 1 {
		t.Fatal("duplicate generation")
	}
	var n int
	must(t, d.db.QueryRowContext(t.Context(), "SELECT count(*) FROM messages WHERE bot_card IS NOT NULL AND id<>'bot'").Scan(&n))
	if n != 1 {
		t.Fatal("expected one shared card")
	}
}

// TestOnDayRevocation ensures a change during model work discards even a draft.
func TestOnDayRevocation(t *testing.T) {
	for _, query := range []string{"DELETE FROM footprints", "DELETE FROM plaza_album_photos", "UPDATE messages SET recalled_at=1 WHERE id='first'", "UPDATE user_sessions SET revoked_at=1", "UPDATE life_policy SET enabled=0"} {
		t.Run(query, func(t *testing.T) {
			d, q := dayBook(t)
			m := &lifeProvider{during: func() { _, e := d.db.ExecContext(t.Context(), query); must(t, e) }}
			q.IDs = []string{"first", "place", "pic"}
			q.AlbumImages = []string{"masked"}
			q.Action = "preview"
			q.Token = sessions(t, d, m)("a", q).Token
			q.Action = "confirm"
			_, e := d.Life(t.Context(), "a", "paid", q, m, nil)
			if e != nil && !errors.Is(e, store.Forbidden) {
				t.Fatal(e)
			}
			var n int
			must(t, d.db.QueryRowContext(t.Context(), "SELECT (SELECT count(*) FROM life_drafts)+count(*) FROM messages WHERE bot_card IS NOT NULL AND id<>'bot'").Scan(&n))
			if m.calls != 1 || n != 0 {
				t.Fatal("stale result committed")
			}
		})
	}
}

// TestOnDayConcurrentConfirm checks one reservation and no second delivery after lost responses.
func TestOnDayConcurrentConfirm(t *testing.T) {
	d, q := dayBook(t)
	q.Action = "preview"
	q.IDs = []string{"first"}
	q.Token = sessions(t, d, &lifeProvider{})("a", q).Token
	q.Action = "confirm"
	var group sync.WaitGroup
	for range 8 {
		group.Go(func() {
			defer func() {
				if recover() != nil {
					t.Error("unexpected panic")
				}
			}()
			if _, e := d.Life(t.Context(), "a", "paid", q, &lifeProvider{}, nil); e != nil {
				t.Error(e)
			}
		})
	}
	group.Wait()
	var n int
	must(t, d.db.QueryRowContext(t.Context(), "SELECT count(*) FROM life_calls").Scan(&n))
	if n != 1 {
		t.Fatal("duplicate billing")
	}
}

// TestOnDayLoginAndRetry exercises session substitution, a changed footprint
// before retry, and idempotent receipts after an actual transport retry.
func TestOnDayLoginAndRetry(t *testing.T) {
	for _, alter := range []bool{false, true} {
		d, q := dayBook(t)
		ctx := t.Context()
		q.Action = "preview"
		q.IDs = []string{"place"}
		preview := sessions(t, d, &lifeProvider{})("a", q)
		q.Action = "confirm"
		q.Token = preview.Token
		_, err := d.db.ExecContext(ctx, `INSERT INTO user_sessions(id,user_id,device_id,refresh_token_hash,expires_at)
 VALUES('other','a','other','other',?)`, d.now().Add(time.Hour).Unix())
		must(t, err)
		q.Session = "other"
		if sessions(t, d, &lifeProvider{})("a", q).Message == "" {
			t.Fatal("different session used consent")
		}
		q.Session = "day"
		d.waitRetry = func(ctx context.Context) error {
			if !alter {
				return ctx.Err()
			}
			_, e := d.db.ExecContext(ctx, "UPDATE footprints SET title='edited'")
			return e
		}
		m := &retryLife{}
		v, err := d.Life(ctx, "a", "paid", q, m, nil)
		must(t, err)
		var calls, cards int
		must(t, d.db.QueryRowContext(ctx, "SELECT (SELECT count(*) FROM life_calls), count(*) FROM messages WHERE bot_card IS NOT NULL AND id<>'bot'").Scan(&calls, &cards))
		if calls != 1 || len(v.Tasks) != 1 || v.Tasks[0].ID != preview.RequestID {
			t.Fatal("wrong receipt")
		}
		if alter && (m.calls != 1 || cards != 0) || !alter && (m.calls != 2 || cards != 1) {
			t.Fatal("unsafe retry or duplicate delivery")
		}
	}
}

// TestOnDayHistoryFlags exposes only an exclusion bit, never a bot key or original reference.
func TestOnDayHistoryFlags(t *testing.T) {
	d, _ := dayBook(t)
	ctx := t.Context()
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		rows, e := g.Chat.History(ctx, 0)
		if e != nil {
			return e
		}
		for _, row := range rows {
			id := row["id"]
			if _, leaked := row["bot_key"]; leaked {
				t.Fatal("internal key leaked")
			}
			if id == "reply" || id == "generated" {
				if row["day_excluded"] != int64(1) {
					t.Errorf("missing exclusion for %s", id)
				}
			}
			if id == "first" && row["day_excluded"] == int64(1) {
				t.Fatal("excluded ordinary chat")
			}
		}
		return nil
	}))
}

// TestOnDayCancelBeforeConfirm verifies repeated status is read-only, cancellation
// fences late confirms and never rewrites a completed result.
func TestOnDayCancelBeforeConfirm(t *testing.T) {
	for _, done := range []bool{false, true} {
		d, q := dayBook(t)
		m := &lifeProvider{}
		run := sessions(t, d, m)
		read := q
		q.IDs = []string{"first"}
		q.Action = "preview"
		preview := run("a", q)
		q.Action = "confirm"
		q.Token = preview.Token
		read.RequestID = preview.RequestID
		read.Action = "status"
		for range 2 {
			if s := run("a", read); s.Rejected || len(s.Tasks) != 0 {
				t.Fatal("empty status implied rejection")
			}
		}
		if done {
			run("a", q)
		}
		read.Action = "cancel"
		for range 2 {
			s := run("a", read)
			if done {
				if s.Rejected || len(s.Tasks) != 1 || s.Tasks[0].ID != preview.RequestID || s.Tasks[0].Parts[0].Status != "done" {
					t.Fatal("overwrote completion")
				}
			} else if !s.Rejected || s.RequestID != preview.RequestID {
				t.Fatal("missing cancellation barrier")
			}
		}
		if !done {
			if s := run("a", q); !s.Rejected || m.calls != 0 {
				t.Fatal("late confirmation started")
			}
		}
	}
}

// TestOnDayWrongModeCancel cannot issue a misleading acknowledgement in a
// different billing scope. No request has been submitted at this point.
func TestOnDayWrongModeCancel(t *testing.T) {
	d, q := dayBook(t)
	q.Action = "cancel"
	q.RequestID = strings.Repeat("a", 64)
	q.OnDay.Testing = true
	_, e := d.Life(t.Context(), "a", "paid", q, nil, nil)
	if !errors.Is(e, store.Conflict) {
		t.Fatalf("wrong mode cancellation: %v", e)
	}
}
