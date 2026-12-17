package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestAutoDecisionDelivery connects both viewers, checks the committed result and then advances only one reader.
func TestAutoDecisionDelivery(t *testing.T) {
	s, a, b, cid := botFixture(t)
	pair := s.request("GET", "/couple", a, nil, 200)
	if pair["memoir_available"] != false {
		t.Fatal("memoir should be hidden while disabled")
	}
	r := s.request("POST", "/decisions", a, obj{"couple": cid, "action": "create", "title": "晚餐", "options": []string{"面", "饭", "汤"}}, 200)
	if r["auto_card"] != true {
		t.Fatal("missing capability")
	}
	current := r["current"].(map[string]any)
	command := func(user, action string) {
		q := obj{"couple": cid, "action": action, "id": current["id"], "version": current["version"], "index": current["choice"]}
		if action == "submit" {
			q["vote"] = obj{"ratings": []int{0, 3, 1}, "note": "private-note"}
		}
		current = s.request("POST", "/decisions", user, q, 200)["current"].(map[string]any)
	}
	command(a, "submit")
	command(b, "submit")
	command(a, "confirm")
	if len(botHistory(s, a)) != 1 {
		t.Fatal("early result")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	var sockets []*websocket.Conn
	for _, user := range []string{a, b} {
		conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws?last_seq=0", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + user}}})
		check(t, err)
		defer func() { check(t, conn.CloseNow()) }()
		var invite ws.Event
		check(t, wsjson.Read(ctx, conn, &invite))
		sockets = append(sockets, conn)
	}
	command(b, "confirm")
	check(t, s.db.FlushBotCards(ctx, s.api.Hub.Publish))
	for i, conn := range sockets {
		var event ws.Event
		for {
			check(t, wsjson.Read(ctx, conn, &event))
			if event.Type == "chat.message" {
				break
			}
		}
		data := event.Data.(map[string]any)
		if data["seq"] != float64(2) || data["read_at"] != nil || data["sender_id"] != []any{pair["user_b_id"], pair["user_a_id"]}[i] {
			t.Fatal("wrong delivery projection")
		}
		raw := data["bot_card"].(string)
		var card store.BotCard
		check(t, json.Unmarshal([]byte(raw), &card))
		if card.Selected != "饭" || strings.Join(card.Unselected, "/") != "面/汤" || strings.Contains(raw, "private-note") || card.Pending {
			t.Fatal("incorrect or private result")
		}
	}
	s.request("POST", "/chat/read", a, obj{"seq": 2}, 200)
	if botHistory(s, a)[1].(map[string]any)["read_at"] == nil || botHistory(s, b)[1].(map[string]any)["read_at"] != nil {
		t.Fatal("read time shared")
	}
}

// TestMemoirAvailability checks actual panel availability, including disabled subfeatures.
func TestMemoirAvailability(t *testing.T) {
	s, a, _, _ := botFixture(t)
	admin := token(s.login("admin"))
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": crypto.Opaque()}, 200)
	s.request("PUT", "/admin/finance-ai", admin, obj{"enabled": true, "paid_confirmed": true}, 200)
	for _, enabled := range []bool{true, false} {
		s.request("PUT", "/admin/life-ai", admin, obj{"feature": "memoir", "enabled": enabled}, 200)
		if s.request("GET", "/couple", a, nil, 200)["memoir_available"] != enabled {
			t.Fatal("incorrect menu capability")
		}
	}
}
