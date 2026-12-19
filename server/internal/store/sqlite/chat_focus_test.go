package sqlite

import (
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestChatFocusRace upgrades existing messages and races both limits across UTC+8 midnight.
func TestChatFocusRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	ids := make([]string, 12)
	var pair string
	must(t, old.Within(ctx, "a", true, func(g store.Group) error {
		pair = g.Pair.ID
		for i := range ids {
			row, _, err := g.Chat.Send(ctx, store.Message{ClientMsgID: uuid.Must(uuid.NewV7()).String(), MsgType: "text", ContentMD: "before"})
			if err != nil {
				return err
			}
			ids[i] = row["id"].(string)
		}
		return nil
	}))
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER IF EXISTS clear_focus; DROP TRIGGER IF EXISTS recall_focus; DROP TABLE IF EXISTS chat_pins; DROP TABLE IF EXISTS chat_invites; DROP TABLE IF EXISTS chat_quota; DROP TABLE IF EXISTS chat_muted; PRAGMA user_version=27")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	now := time.Date(2026, 12, 12, 15, 59, 59, 0, time.UTC)
	d.now = func() time.Time { return now }
	run := func(actor string, op store.FocusAction, id string, at int64) error {
		_, e := d.ChatFocus(ctx, actor, store.FocusRequest{Couple: pair, Message: id, Action: op, At: at})
		return e
	}
	later := now.Unix() + 60
	must(t, run("b", "mute", "", 0))
	if !errors.Is(run("a", "invite", ids[0], later), store.Forbidden) {
		t.Fatal("disabled invites accepted")
	}
	must(t, run("b", "unmute", "", 0))
	var wg sync.WaitGroup
	for _, id := range ids {
		wg.Go(func() {
			if e := run("a", "pin", id, later); e != nil && !errors.Is(e, store.Conflict) {
				t.Error(e)
			}
			if e := run("a", "invite", id, later); e != nil && !errors.Is(e, store.ErrFocusLimit) {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	read := func() store.FocusView {
		v, e := d.ChatFocus(ctx, "b", store.FocusRequest{Couple: pair})
		must(t, e)
		return v
	}
	v := read()
	if len(v.Pins) != 3 || len(v.Invites) != 10 {
		t.Fatal("concurrent limits", len(v.Pins), len(v.Invites))
	}
	first, second := v.Invites[0]["message"].(string), v.Invites[1]["message"].(string)
	must(t, run("b", "decline", first, 0))
	must(t, run("b", "accept", second, 0))
	var fresh string
	for _, id := range ids {
		if errors.Is(run("a", "invite", id, later), store.ErrFocusLimit) {
			fresh = id
			break
		}
	}
	if fresh == "" {
		t.Fatal("lost daily limit")
	}
	now = now.Add(time.Second)
	if !errors.Is(run("a", "invite", first, later), store.Conflict) {
		t.Fatal("decline allowed repeat")
	}
	must(t, run("a", "invite", fresh, later))
	now = now.Add(time.Minute)
	if len(read().Pins) != 0 {
		t.Fatal("expired pin")
	}
	must(t, run("b", "pin", first, 0))
	if !errors.Is(run("b", "accept", fresh, 0), store.Conflict) {
		t.Fatal("late accept")
	}
	must(t, run("b", "claim", second, 0))
	if !errors.Is(run("b", "claim", second, 0), store.Conflict) {
		t.Fatal("duplicate delivery")
	}
	_, err = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", pair)
	must(t, err)
	if !errors.Is(run("a", "pin", first, 0), store.Forbidden) {
		t.Fatal("archived pair")
	}
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT (SELECT count(*) FROM chat_invites)+(SELECT count(*) FROM chat_pins)").Scan(&n))
	if n != 0 {
		t.Fatal("archived references")
	}
}
