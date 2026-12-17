package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"encoding/json"
	"testing"
)

// TestCardReceipts guards per-user read projection, once-only delivery and in-place completion.
func TestCardReceipts(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	card := store.BotCard{Kind: "decision", Bot: "xuan", Title: "晚餐", Selected: "火锅", Unselected: []string{"烤肉"}, Pending: true}
	row, err := d.SendBotCard(ctx, nil, "a", p.ID, "round:1", card)
	must(t, err)
	duplicate, err := d.SendBotCard(ctx, nil, "a", p.ID, "round:1", card)
	must(t, err)
	if row["id"] != duplicate["id"] {
		t.Fatal("duplicate")
	}
	var deliveries int
	push := func(pair store.Pair, from, kind string, data any) {
		deliveries++
		if from == pair.A || data.(store.Row)["id"] != row["id"] {
			t.Fatal("projection")
		}
	}
	must(t, d.FlushBotCards(ctx, push))
	if deliveries != 2 {
		t.Fatal(deliveries)
	}
	must(t, d.ReviewDecision(ctx, func(_ context.Context, title, chosen string) string {
		if title != "晚餐" || chosen != "火锅" {
			t.Fatal("unexpected source")
		}
		return "点一个鸳鸯锅吧"
	}))
	must(t, d.FlushBotCards(ctx, push))
	if deliveries != 4 {
		t.Fatal("review update missing")
	}
	check := func(uid string, read bool) {
		t.Helper()
		err := d.tx(ctx, func(tx *sql.Tx) error {
			s := scope{t: tx, uid: uid, cid: p.ID, now: 10, write: true}
			rows, e := s.History(ctx, 0)
			if e != nil {
				return e
			}
			if len(rows) != 1 || rows[0]["sender_id"] == uid || (rows[0]["read_at"] != nil) != read {
				t.Fatal("incorrect personal read cursor")
			}
			var c store.BotCard
			if e = json.Unmarshal([]byte(rows[0]["bot_card"].(string)), &c); e != nil {
				return e
			}
			if c.Pending || c.Body == "" {
				t.Fatal("completion lost")
			}
			if s.Recall(ctx, row["id"].(string)) == nil {
				t.Fatal("shared card recalled")
			}
			return s.Read(ctx, row["seq"].(int64))
		})
		must(t, err)
	}
	check("a", false)
	check("b", false)
	check("a", true)
	check("b", true)
}
