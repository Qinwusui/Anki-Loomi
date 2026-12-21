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

// TestBoardUpgradeConcurrent opens v32, races retries and additions, then verifies paged history and purge.
func TestBoardUpgradeConcurrent(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	_, err := old.db.ExecContext(ctx, "DROP TABLE IF EXISTS board_ops; DROP TRIGGER IF EXISTS clear_boards; PRAGMA user_version=32")
	must(t, err)
	path := filepath.Join(t.TempDir(), "upgrade.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	board := uuid.NewString()
	run := func(op *store.BoardOp, after int64) store.BoardPage {
		var page store.BoardPage
		e := d.Within(ctx, "a", op != nil, func(g store.Group) error {
			var e error
			page, e = g.Boards.Apply(ctx, store.BoardRequest{Couple: p.ID, Op: op, After: after})
			return e
		})
		if e != nil {
			t.Error(e)
		}
		return page
	}
	q := &store.BoardOp{Kind: "create", ID: board, Board: board, Name: "private board"}
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() { run(q, 0) })
	}
	wg.Wait()
	var raw []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT body FROM board_ops").Scan(&raw))
	if bytes.Contains(raw, []byte(q.Name)) {
		t.Fatal("plaintext")
	}
	for range 25 {
		wg.Go(func() {
			run(&store.BoardOp{Kind: "draw", ID: uuid.NewString(), Board: board, Width: 4, Points: []int{25}}, 0)
		})
	}
	wg.Wait()
	page := run(nil, 0)
	if !page.More || len(page.Rows) != 20 || page.Rows[19].Seq != 20 {
		t.Fatal("page 1")
	}
	page = run(nil, 20)
	if page.More || len(page.Rows) != 6 || page.Rows[5].Seq != 26 {
		t.Fatal("page 2")
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", p.ID)
	must(t, err)
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM board_ops").Scan(&n))
	if n != 0 {
		t.Fatal("retained")
	}
}

// TestBoardClearRace proves that a concurrent stroke is either visible or rejected as an old draft.
// A consent cannot accidentally clear a stroke that was not on the screen when it was requested.
func TestBoardClearRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	board := uuid.NewString()
	write := func(user string, op store.BoardOp) error {
		return d.Within(ctx, user, true, func(g store.Group) error {
			_, e := g.Boards.Apply(ctx, store.BoardRequest{Couple: pair.ID, Op: &op})
			return e
		})
	}
	create := store.BoardOp{Kind: store.BoardCreate, ID: board, Board: board, Name: "family"}
	if !errors.Is(write("c", create), store.Forbidden) {
		t.Fatal("different active pair")
	}
	must(t, write("a", create))
	ask := store.BoardOp{Kind: store.BoardAsk, ID: uuid.NewString(), Board: board, Base: 1}
	must(t, write("a", ask))
	clear := store.BoardOp{Kind: store.BoardClear, ID: uuid.NewString(), Board: board, Base: 2}
	draw := store.BoardOp{Kind: store.BoardDraw, ID: uuid.NewString(), Board: board, Points: []int{42}, Width: 7}
	var wg sync.WaitGroup
	var cleared, drawn error
	wg.Go(func() { cleared = write("b", clear) })
	wg.Go(func() { drawn = write("a", draw) })
	wg.Wait()
	if cleared == nil {
		if !errors.Is(drawn, store.Conflict) {
			t.Fatal("old epoch accepted", drawn)
		}
		must(t, write("b", clear))
	} else {
		if !errors.Is(cleared, store.Conflict) {
			t.Fatal("invalid consent", cleared)
		}
		must(t, drawn)
		must(t, write("a", draw))
	}
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM board_ops WHERE couple=?", pair.ID).Scan(&count))
	if count != 3 {
		t.Fatal("lost update or duplicate")
	}
}
