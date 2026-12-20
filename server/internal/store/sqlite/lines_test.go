package sqlite

import (
	"bytes"
	"errors"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
)

// TestLinesMigrationRace upgrades an existing pair from v37. Two devices submit
// conflicting moves and the opponent races an outstanding takeback.
func TestLinesMigrationRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	_, e = d.db.ExecContext(ctx, "DROP TABLE IF EXISTS pair_lines; DROP TRIGGER IF EXISTS clear_lines; PRAGMA user_version=37")
	must(t, e)
	path := filepath.Join(t.TempDir(), "v37.db")
	must(t, d.Backup(ctx, path))
	db, e := Open(ctx, path, config.Config{Master: d.key})
	must(t, e)
	defer func() { must(t, db.Close()) }()
	var version int
	must(t, db.db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&version))
	if version != 38 {
		t.Fatal("missing upgrade")
	}
	run := func(uid string, q store.LineRequest) (store.LineBook, error) {
		var result store.LineBook
		q.Couple = p.ID
		err := db.Within(ctx, uid, q.Action != "Read", func(g store.Group) error {
			var inner error
			result, inner = g.Lines.Play(ctx, q)
			return inner
		})
		return result, err
	}
	v, e := run("a", store.LineRequest{Action: "Invite", Kind: "Five", Mode: "Async"})
	must(t, e)
	id := v.Round.ID
	_, e = run("b", store.LineRequest{Action: "Accept", Revision: 1, ID: id})
	must(t, e)
	race := func(a, b string, x, y store.LineRequest) {
		t.Helper()
		var wg sync.WaitGroup
		var outcomes [2]error
		wg.Go(func() { _, outcomes[0] = run(a, x) })
		wg.Go(func() { _, outcomes[1] = run(b, y) })
		wg.Wait()
		firstWon := outcomes[0] == nil && errors.Is(outcomes[1], store.Conflict)
		secondWon := outcomes[1] == nil && errors.Is(outcomes[0], store.Conflict)
		if !firstWon && !secondWon {
			t.Fatal(outcomes)
		}
	}
	cell1, cell2 := 0, 224
	race("a", "a", store.LineRequest{Action: "Play", Revision: 2, ID: id, Cell: &cell1}, store.LineRequest{Action: "Play", Revision: 2, ID: id, Cell: &cell2})
	cell3 := 1
	race("b", "a", store.LineRequest{Action: "Play", Revision: 3, ID: id, Cell: &cell3}, store.LineRequest{Action: "Undo", Revision: 3, ID: id})
	v, e = run("b", store.LineRequest{Action: "Read"})
	must(t, e)
	if v.Revision != 4 || (v.Round.Undo != nil) != (len(v.Round.Moves) == 1) {
		t.Fatal("non-atomic turn")
	}
	var payload []byte
	must(t, db.db.QueryRowContext(ctx, "SELECT payload FROM pair_lines WHERE couple=?", p.ID).Scan(&payload))
	if bytes.Contains(payload, []byte(id)) {
		t.Fatal("plaintext")
	}
	_, e = db.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", p.ID)
	must(t, e)
	var n int
	must(t, db.db.QueryRowContext(ctx, "SELECT count(*) FROM pair_lines").Scan(&n))
	if n != 0 {
		t.Fatal("games retained")
	}
}
