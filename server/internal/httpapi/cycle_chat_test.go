package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
)

// TestCycleChatHTTP 使用本地认证账号、真实 WebSocket 和 SQLite 验证完整协议，
// 即时消息与离线重放均只携带兼容信封，卡片每次都需在线重新查询。
func TestCycleChatHTTP(t *testing.T) {
	s := setup(t)
	email := "owner@example.org"
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
	owner := s.request("POST", "/auth/register", "", obj{"email": email, "code": s.mail.code, "password": s.pw, "gender": "female"}, 200)["user_id"]
	a := token(s.request("POST", "/auth/login", "", obj{"email": email, "password": s.pw, "device_id": "phone"}, 200))
	b := token(s.login("b"))
	outsider := token(s.login("c"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	date, mood, note := "2000-01-02", crypto.Opaque()[:28], crypto.Opaque()
	data := obj{"owner_id": owner, "periods": []obj{}, "days": []obj{{"date": date, "mood": mood, "note": note}}, "revision": 0, "paused": false}
	s.request("PUT", "/cycle", a, data, 200)
	const preview = "/cycle/chat/preview"
	const send = "/cycle/chat/send"
	const cards = "/cycle/chat/cards"
	selection := obj{"owner_id": owner, "couple_id": cid, "date": date, "fields": []string{"mood"}, "offset_minutes": 0}
	post := func(path, token string, body any, status int) obj {
		t.Helper()
		return s.request("POST", path, token, body, status)
	}
	post(preview, "", selection, 401)
	post(preview, b, selection, 403)
	post(preview, outsider, selection, 403)
	for _, field := range []string{"owner_id", "couple_id", "date", "fields", "offset_minutes"} {
		saved := selection[field]
		delete(selection, field)
		post(preview, a, selection, 400)
		selection[field] = saved
	}
	selection["fields"] = []string{"mood", "note"}
	post(preview, a, selection, 400)
	selection["fields"] = []string{"mood"}
	selection["owner_id"] = "other"
	post(preview, a, selection, 403)
	selection["owner_id"] = owner
	selection["couple_id"] = "foreign"
	post(preview, a, selection, 403)
	selection["couple_id"] = cid
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	dial := func() *websocket.Conn {
		t.Helper()
		socket, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{
			HTTPHeader: http.Header{"Authorization": {"Bearer " + b}},
		})
		check(t, err)
		t.Cleanup(func() { check(t, socket.CloseNow()) })
		return socket
	}
	read := func(socket *websocket.Conn, kind string) obj {
		t.Helper()
		if kind == "pong" {
			check(t, wsjson.Write(ctx, socket, obj{"type": "ping"}))
		}
		var ev obj
		check(t, wsjson.Read(ctx, socket, &ev))
		if ev["type"] != kind {
			t.Fatal("unexpected websocket event")
		}
		return ev
	}
	socket := dial()
	read(socket, "pong")
	pending := post(preview, a, selection, 200)
	read(socket, "pong")
	card := pending["card"].(map[string]any)
	expected := map[string]any{"owner_id": owner, "date": date, "items": []any{map[string]any{"field": "mood", "value": mood}}, "snapshot": true}
	if !reflect.DeepEqual(expected, card) || len(pending) != 3 {
		t.Fatal("invalid selection or private note leaked")
	}
	key, err := uuid.NewV7()
	check(t, err)
	req := obj{"selection": selection, "token": pending["token"], "client_msg_id": key.String(), "content_md": "收到"}
	req["card"] = card
	post(send, a, req, 400)
	delete(req, "card")
	post(send, b, req, 403)
	post(send, outsider, req, 403)
	row := post(send, a, req, 200)
	if row["content_md"] != "[日历卡片]\n收到" || row["cycle_card"] != float64(1) || row["msg_type"] != "quote" {
		t.Fatal("invalid message envelope")
	}
	raw, err := json.Marshal(row)
	check(t, err)
	for _, value := range []string{mood, note, date, pending["token"].(string), "offset_minutes", "snapshot", "selection", "owner_id"} {
		if bytes.Contains(raw, []byte(value)) {
			t.Fatal("sensitive data in chat envelope")
		}
	}
	assertRow := func(other any) {
		t.Helper()
		if !reflect.DeepEqual(map[string]any(row), other) {
			t.Fatal("message replay differs from send response")
		}
	}
	assertRow(read(socket, "chat.message")["data"])
	assertRow(map[string]any(post(send, a, req, 200)))
	req["content_md"] = "变更"
	post(send, a, req, 409)
	req["content_md"] = "收到"
	second, err := uuid.NewV7()
	check(t, err)
	req["client_msg_id"] = second.String()
	post(send, a, req, 409)
	read(socket, "pong")
	history := s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)
	if len(history) != 1 {
		t.Fatal("duplicate card in history")
	}
	assertRow(history[0])
	mid := row["id"].(string)
	query := obj{"couple_id": cid, "ids": []string{mid, "missing"}}
	post(cards, "", query, 401)
	post(cards, outsider, query, 403)
	post(cards, b, obj{"couple_id": "other", "ids": []string{mid}}, 403)
	post(cards, b, obj{"couple_id": cid, "ids": make([]string, 51)}, 400)
	post(cards, b, obj{"couple_id": cid, "ids": []string{}}, 400)
	reconnected := dial()
	assertRow(read(reconnected, "chat.message")["data"])
	result := post(cards, b, query, 200)
	if len(result) != 1 || !reflect.DeepEqual(result["cards"], map[string]any{mid: expected}) {
		t.Fatal("invalid online card batch")
	}
	post("/chat/messages/"+mid+"/recall", a, nil, 200)
	read(reconnected, "chat.recall")
	if len(post(cards, b, query, 200)["cards"].(map[string]any)) != 0 {
		t.Fatal("recalled card disclosed")
	}
	post(send, a, req, 409)
	recalled := s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)[0].(map[string]any)
	if recalled["cycle_card"] != float64(0) || recalled["content_md"] != "" || recalled["recalled_at"] == nil {
		t.Fatal("recall did not clear card")
	}
}
