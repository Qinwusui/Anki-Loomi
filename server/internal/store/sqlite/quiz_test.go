package sqlite

import (
	"bytes"
	"errors"
	"fmt"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// TestQuizMigrationRace upgrades v36 with pre-existing daily content, races both
// turn orders, then decrypts the current record to check physical answer removal.
func TestQuizMigrationRace(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	pair, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	_, e = d.db.ExecContext(ctx, "INSERT INTO daily_questions VALUES('old',?,'legacy',1)", pair.ID)
	must(t, e)
	_, e = d.db.ExecContext(ctx, "DROP TABLE IF EXISTS pair_quizzes; DROP TRIGGER IF EXISTS clear_quizzes; PRAGMA user_version=36")
	must(t, e)
	path := filepath.Join(t.TempDir(), "v36.db")
	must(t, d.Backup(ctx, path))
	upgraded, e := Open(ctx, path, config.Config{Master: d.key})
	must(t, e)
	defer func() { must(t, upgraded.Close()) }()
	var v int
	must(t, upgraded.db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&v))
	if v != 37 {
		t.Fatal("did not upgrade")
	}
	run := func(uid string, q store.QuizRequest) (store.QuizBook, error) {
		var result store.QuizBook
		q.Couple = pair.ID
		err := upgraded.Within(ctx, uid, q.Action != store.QuizRead, func(g store.Group) error {
			var inner error
			result, inner = g.Quizzes.Play(ctx, q)
			return inner
		})
		return result, err
	}
	play := func(uid string, q store.QuizRequest) store.QuizBook {
		t.Helper()
		out, err := run(uid, q)
		must(t, err)
		return out
	}
	storage := func() []byte {
		var sealed []byte
		var rev int64
		must(t, upgraded.db.QueryRowContext(ctx, "SELECT revision,payload FROM pair_quizzes WHERE couple=?", pair.ID).Scan(&rev, &sealed))
		if bytes.Contains(sealed, []byte("private")) {
			t.Fatal("plaintext at rest")
		}
		plain, err := crypto.Open(d.key, fmt.Sprintf("quiz:%s:%d", pair.ID, rev), sealed)
		must(t, err)
		return plain
	}
	read := store.QuizRequest{Action: store.QuizRead}
	if _, err := run("c", read); !errors.Is(err, store.Forbidden) {
		t.Fatal("wrong membership", err)
	}
	invite := store.QuizRequest{Action: store.QuizInvite, Kind: "Dare", Question: "private task"}
	id := play("a", invite).Rounds[0].ID
	submit := store.QuizRequest{Action: store.QuizAnswer, ID: id, Answer: "private answer"}
	play("b", submit)
	if !bytes.Contains(storage(), []byte("private answer")) {
		t.Fatal("missing sealed answer")
	}
	play("b", store.QuizRequest{Action: store.QuizSkip, ID: id})
	if bytes.Contains(storage(), []byte("private answer")) {
		t.Fatal("answer retained after skip")
	}
	for turn := range 6 {
		invite.Revision = play("b", read).Revision
		submit.ID = play("b", invite).Rounds[0].ID
		skip := store.QuizRequest{Action: store.QuizSkip, ID: submit.ID}
		if turn%3 == 0 {
			play("a", submit)
		}
		var wg sync.WaitGroup
		var outcomes [2]error
		wg.Go(func() { _, outcomes[0] = run("b", submit) })
		wg.Go(func() {
			other := skip
			if turn%3 == 1 {
				other = submit
			}
			_, outcomes[1] = run("a", other)
		})
		wg.Wait()
		r := play("a", read).Rounds[0]
		if r.Phase == store.QuizRevealed {
			if turn%3 == 2 || r.Answers == nil || outcomes[0] != nil || (turn%3 == 0) != errors.Is(outcomes[1], store.Conflict) {
				t.Fatal("non-atomic reveal", outcomes)
			}
		} else if r.Phase != store.QuizSkipped || r.Answers != nil || r.Submitted || turn%3 == 1 || outcomes[1] != nil {
			t.Fatal("non-atomic skip", outcomes)
		}
	}
	if len(play("a", read).Rounds) != 3 {
		t.Fatal("unbounded history")
	}
	_, e = upgraded.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", pair.ID)
	must(t, e)
	var count int
	must(t, upgraded.db.QueryRowContext(ctx, "SELECT count(*) FROM pair_quizzes").Scan(&count))
	if count != 0 {
		t.Fatal("archive retained quiz")
	}
	must(t, upgraded.db.QueryRowContext(ctx, "SELECT count(*) FROM daily_questions WHERE title='legacy'").Scan(&count))
	if count != 1 {
		t.Fatal("daily content changed")
	}
}
