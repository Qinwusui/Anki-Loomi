package sqlite

import (
	"errors"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestChatStarsUpgradeRace preserves old history and serializes competing adds against recall.
func TestChatStarsUpgradeRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	var cid, id string
	must(t, old.Within(ctx, "a", true, func(g store.Group) error {
		row, _, err := g.Chat.Send(ctx, store.Message{ClientMsgID: uuid.Must(uuid.NewV7()).String(), MsgType: "text", ContentMD: "before"})
		if err == nil {
			cid, id = g.Pair.ID, row["id"].(string)
		}
		return err
	}))
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER clear_stars; DROP TRIGGER recall_stars; DROP TABLE chat_stars; PRAGMA user_version=26")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	q := store.ChatStar{Couple: cid, Message: id, Shared: true, Tags: "tags"}
	_, err = d.ChatStars(ctx, "b", q)
	must(t, err)
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if _, e := d.ChatStars(ctx, "b", q); !errors.Is(e, store.Conflict) {
				t.Error("stale update", e)
			}
		})
	}
	wg.Go(func() {
		if e := d.Within(ctx, "a", true, func(g store.Group) error { return g.Chat.Recall(ctx, id) }); e != nil {
			t.Error(e)
		}
	})
	wg.Wait()
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM chat_stars").Scan(&n))
	if n != 0 {
		t.Fatal("dangling reference")
	}
}

// TestChatStarArchive verifies ciphertext at rest, cooling restrictions and irreversible expiry.
func TestChatStarArchive(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	var q store.ChatStar
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		row, _, err := g.Chat.Send(ctx, store.Message{ClientMsgID: uuid.Must(uuid.NewV7()).String(), MsgType: "text", ContentMD: "original"})
		if err == nil {
			q = store.ChatStar{Couple: g.Pair.ID, Message: row["id"].(string), Tags: "private tag"}
		}
		return err
	}))
	_, err := d.ChatStars(ctx, "a", q)
	must(t, err)
	var raw []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT tags FROM chat_stars").Scan(&raw))
	if string(raw) == q.Tags {
		t.Fatal("plaintext")
	}
	_, err = d.Pair(ctx, "a", "unbind", "")
	must(t, err)
	if _, err = d.ChatStars(ctx, "a", store.ChatStar{Couple: q.Couple}); !errors.Is(err, store.Forbidden) {
		t.Fatal("cooling exposed tags", err)
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", q.Couple)
	must(t, err)
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM chat_stars").Scan(&n))
	if n != 0 {
		t.Fatal("archive retained stars")
	}
}
