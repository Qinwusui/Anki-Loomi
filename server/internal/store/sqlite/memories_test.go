package sqlite

import (
	"bytes"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestMemoriesUpgradeConcurrent checks source isolation and that delayed acceptance cannot undo withdrawal.
func TestMemoriesUpgradeConcurrent(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	var cid string
	must(t, old.Within(ctx, "a", true, func(g store.Group) error {
		cid = g.Pair.ID
		for range 6 {
			if _, _, err := g.Chat.Send(ctx, store.Message{ClientMsgID: uuid.Must(uuid.NewV7()).String(), MsgType: "text", ContentMD: "我喜欢蓝色"}); err != nil {
				return err
			}
		}
		return nil
	}))
	_, err := old.db.ExecContext(ctx, `UPDATE messages SET bot_key='robot' WHERE seq=2;
 UPDATE messages SET bot_card='{}' WHERE seq=3;
 INSERT INTO cycle_chat_cards SELECT id,x'00' FROM messages WHERE seq=4;
 UPDATE messages SET msg_type='quote' WHERE seq=5;
 UPDATE messages SET created_at=NULL WHERE seq=6;
 DROP TRIGGER IF EXISTS clear_memories; DROP TABLE IF EXISTS shared_memories;
 DROP TRIGGER IF EXISTS clear_detached_replies; DROP TRIGGER IF EXISTS exclude_detached_replies;
 DROP TRIGGER IF EXISTS recall_detached_replies; DROP TABLE IF EXISTS detached_replies; PRAGMA user_version=33`)
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	read := func(who string, q store.MemoryRequest) (out store.MemoryPage, e error) {
		q.Couple = cid
		e = d.Within(ctx, who, true, func(g store.Group) error {
			var err error
			out, err = g.Memories.Apply(ctx, q)
			return err
		})
		return
	}
	q := store.MemoryRequest{Action: "List"}
	page, err := read("a", q)
	must(t, err)
	if len(page.Suggestions) != 1 || len(page.Shared) != 0 {
		t.Fatal("restricted messages admitted")
	}
	if _, err = read("c", q); !errors.Is(err, store.Forbidden) {
		t.Fatal("other couple", err)
	}
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM shared_memories").Scan(&n))
	if n != 0 {
		t.Fatal("persisted suggestions")
	}
	key := uuid.NewString()
	proposal := store.MemoryRequest{Action: "Propose", ID: key, Value: &store.MemoryValue{Kind: "Health", Text: "主动填入的内容"}}
	_, err = read("a", proposal)
	must(t, err)
	var raw []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT body FROM shared_memories").Scan(&raw))
	if bytes.Contains(raw, []byte(proposal.Value.Text)) {
		t.Fatal("plaintext")
	}
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if _, e := read("b", store.MemoryRequest{Action: "Accept", ID: key}); e != nil && !errors.Is(e, store.Conflict) {
				t.Error(e)
			}
		})
	}
	wg.Go(func() {
		if _, e := read("a", store.MemoryRequest{Action: "Revoke", ID: key}); e != nil {
			t.Error(e)
		}
	})
	wg.Wait()
	page, err = read("b", q)
	must(t, err)
	if len(page.Shared) != 0 {
		t.Fatal("resurrected")
	}
	must(t, d.db.QueryRowContext(ctx, "SELECT count(body) FROM shared_memories").Scan(&n))
	if n != 0 {
		t.Fatal("retained body")
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", cid)
	must(t, err)
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM shared_memories").Scan(&n))
	if n != 0 {
		t.Fatal("retained pair data")
	}
}

// TestMemoriesExpiry uses the transaction clock. Offline acceptance cannot restore an expired copy.
func TestMemoriesExpiry(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	clock := time.Now()
	d.now = func() time.Time { return clock }
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	key := uuid.NewString()
	update := func(user string, q store.MemoryRequest) error {
		q.Couple = p.ID
		return d.Within(ctx, user, true, func(g store.Group) error {
			page, e := g.Memories.Apply(ctx, q)
			if e == nil && q.Action == "List" && len(page.Shared) != 0 {
				t.Fatal("expired content visible")
			}
			return e
		})
	}
	value := store.MemoryValue{Kind: "Promise", Text: "周末见面", Until: clock.Unix() + 1}
	must(t, update("a", store.MemoryRequest{Action: "Propose", ID: key, Value: &value}))
	clock = clock.Add(time.Second)
	if err := update("b", store.MemoryRequest{Action: "Accept", ID: key}); !errors.Is(err, store.Conflict) {
		t.Fatal("accepted an expired proposal", err)
	}
	must(t, update("b", store.MemoryRequest{Action: "List"}))
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(body) FROM shared_memories").Scan(&n))
	if n != 0 {
		t.Fatal("expired payload retained")
	}
}
