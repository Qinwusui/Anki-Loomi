package sqlite

import (
	"context"
	"errors"
	"strings"
	"testing"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestBotMaterials covers the exact provider boundary with a fake service.
func TestBotMaterials(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET gender='male',nickname='示例昵称' WHERE id IN ('a','b')")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE finance_ai_config SET enabled=1,key_hash='test'")
	must(t, err)
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		for _, text := range []string{"我们想去公园", "示例昵称 手机号 18912345678", "经期内容", "/记账 1234元", "@小选 已有决定"} {
			u, e := uuid.NewV7()
			if e != nil {
				return e
			}
			if _, _, e = g.Chat.Send(ctx, store.Message{ClientMsgID: u.String(), MsgType: "text", ContentMD: text}); e != nil {
				return e
			}
		}
		return nil
	}))
	_, err = d.SendBotCard(ctx, nil, "a", p.ID, "fake", store.BotCard{Kind: "answer", Bot: "yu", Title: "不可取材", Body: "不能再次输出"})
	must(t, err)
	q := bot.Request{ID: uuid.NewString(), Action: "ask", Couple: p.ID, Text: "/建议 给示例昵称建议"}
	var calls int
	provider := func(_ context.Context, prompt string, images []string) (string, error) {
		calls++
		if !strings.Contains(prompt, "公园") || len(images) != 0 {
			t.Fatal("missing relevant message")
		}
		for _, forbidden := range []string{"经期", "18912345678", "示例昵称", "1234元", "已有决定", "不能再次输出"} {
			if strings.Contains(prompt, forbidden) {
				t.Fatal("unexpected private context")
			}
		}
		return "可以周末去散步。\n手机号 13912345678", nil
	}
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	must(t, err)
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	must(t, err)
	if calls != 1 {
		t.Fatal("provider called on retry")
	}
	var card string
	must(t, d.db.QueryRowContext(ctx, "SELECT bot_card FROM messages WHERE couple_id=? ORDER BY seq DESC LIMIT 1", p.ID).Scan(&card))
	if !strings.Contains(card, "去散步") || strings.Contains(card, "13912345678") {
		t.Fatal("unsanitized provider output")
	}
	q.ID = uuid.NewString()
	_, _, err = d.BotCommand(ctx, "c", "test", q, provider)
	if !errors.Is(err, store.Forbidden) {
		t.Fatal("wrong pair")
	}
	_, err = d.db.ExecContext(ctx, "INSERT INTO finance_ai_test(user_id) VALUES ('b')")
	must(t, err)
	_, _, err = d.BotCommand(ctx, "a", "test", q, provider)
	if !errors.Is(err, store.Forbidden) || calls != 1 {
		t.Fatal("test account isolation")
	}
}
