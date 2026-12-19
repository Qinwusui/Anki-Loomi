package sqlite

import (
	"bytes"
	"errors"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestDeskNotesUpgradeRace exercises a v28 file, bounded history, rotation wrap, retry and final purge.
func TestDeskNotesUpgradeRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER IF EXISTS clear_desk; DROP TABLE IF EXISTS desk_notes; PRAGMA user_version=28")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	request := func(user string, q store.DeskRequest) (store.DeskResult, error) {
		q.Couple = p.ID
		var r store.DeskResult
		e := d.Within(ctx, user, true, func(g store.Group) error {
			var err error
			r, err = g.Desk.Notes(ctx, q)
			return err
		})
		return r, e
	}
	q := store.DeskRequest{Action: "send", ID: uuid.NewString(), DeskBody: store.DeskBody{Text: "private text"}}
	if _, err = request("c", q); !errors.Is(err, store.Forbidden) {
		t.Fatal("cross pair", err)
	}
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if _, e := request("a", q); e != nil {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	var raw []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT body FROM desk_notes").Scan(&raw))
	if bytes.Contains(raw, []byte(q.Text)) {
		t.Fatal("plaintext")
	}
	for range 20 {
		copy := q
		copy.ID = uuid.NewString()
		_, err = request("b", copy)
		must(t, err)
	}
	first, err := request("a", store.DeskRequest{Action: "list"})
	must(t, err)
	if len(first.Rows) != 20 || !first.More {
		t.Fatal("page boundary")
	}
	last, err := request("b", store.DeskRequest{Action: "list", Before: first.Rows[19].Seq})
	must(t, err)
	if len(last.Rows) != 1 || last.More || last.Rows[0].ID != q.ID {
		t.Fatal("old note lost")
	}
	var cursor int64
	for i := range 22 {
		page, err := request("a", store.DeskRequest{Action: "rotate", Before: cursor})
		must(t, err)
		if len(page.Rows) != 1 || (i == 20 && page.Rows[0].ID != q.ID) || (i == 21 && page.Rows[0].ID != first.Rows[0].ID) {
			t.Fatal("rotation", i)
		}
		cursor = page.Rows[0].Seq
	}
	for _, action := range []store.DeskAction{store.DeskRemove, store.DeskWithdraw} {
		wg.Go(func() {
			if _, e := request("a", store.DeskRequest{Action: action, ID: q.ID}); e != nil && !errors.Is(e, store.Missing) {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM desk_notes WHERE body IS NOT NULL").Scan(&count))
	if count != 20 {
		t.Fatal("withdrawal")
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", p.ID)
	must(t, err)
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM desk_notes").Scan(&count))
	if count != 0 {
		t.Fatal("archive")
	}
}
