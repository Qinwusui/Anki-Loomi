package httpapi

import (
	"context"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
)

// TestDeskNotes verifies history, shared removal, sender-only withdrawal and separate chat delivery.
func TestDeskNotes(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	const path = "/ldr/notes"
	post := func(user, op string, fields obj, status int) obj {
		if fields == nil {
			fields = obj{}
		}
		fields["action"] = op
		if fields["couple"] == nil {
			fields["couple"] = pair
		}
		return s.request("POST", path, user, fields, status)
	}
	post(c, "list", nil, 403)
	post(a, "nudge", obj{"couple": uuid.NewString()}, 403)
	post(a, "send", obj{"id": uuid.NewString(), "text": "   "}, 400)
	post(a, "send", obj{"id": uuid.NewString(), "ink": [][]int{{-1}}}, 400)
	post(a, "send", obj{"id": uuid.NewString(), "ink": [][]int{{1}}, "text": "two"}, 400)
	id := uuid.NewString()
	q := obj{"id": id, "text": "secret"}
	post(a, "send", q, 200)
	post(a, "send", q, 200)
	post(b, "send", q, 409)
	post(a, "send", obj{"id": uuid.NewString(), "ink": [][]int{{0, 1002000}}}, 200)
	rows := func(op string) []any { return post(b, op, nil, 200)["rows"].([]any) }
	history := rows("list")
	if len(history) != 2 || history[1].(map[string]any)["text"] != "secret" || history[0].(map[string]any)["ink"] == nil {
		t.Fatal("history")
	}
	if len(s.request("GET", "/chat/messages", a, nil, 200)["rows"].([]any)) != 0 {
		t.Fatal("notes became chat")
	}
	post(b, "remove", obj{"id": id}, 200)
	if rows("list")[1].(map[string]any)["active"] != false {
		t.Fatal("removed note lost")
	}
	post(b, "withdraw", obj{"id": id}, 403)
	post(a, "withdraw", obj{"id": id}, 200)
	post(a, "send", q, 409)
	if len(rows("list")) != 1 {
		t.Fatal("withdrawn note replayed")
	}
	post(a, "nudge", obj{"id": attachmentID(t)}, 200)
	if len(s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)) != 1 {
		t.Fatal("nudge missing")
	}
	s.request("POST", "/couple/unbind", b, nil, 200)
	post(a, "list", nil, 403)
	post(b, "remove", obj{"id": id}, 409)
}

// TestDeskNudgeLostAck confirms one broadcast pair per action. A later marker closes the WS window without sleeps.
func TestDeskNudgeLostAck(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	info := s.request("GET", "/couple", a, nil, 200)
	pair, uid := info["id"].(string), info["user_a_id"].(string)
	seed := attachmentID(t)
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": seed, "msg_type": "text", "content_md": "seed"}, 200)
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	defer func() { check(t, conn.CloseNow()) }()
	read := func(want string) {
		var event ws.Event
		check(t, wsjson.Read(ctx, conn, &event))
		if event.Type != want {
			t.Fatalf("got %s want %s", event.Type, want)
		}
	}
	read("chat.message")
	q := obj{"couple": pair, "action": "nudge", "id": attachmentID(t)}
	const path = "/ldr/notes"
	var wg sync.WaitGroup
	client := q["id"].(string)
	for range 8 {
		wg.Go(func() {
			if _, e := s.api.sendNudge(ctx, uid, pair, client); e != nil {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	first := s.request("POST", path, a, q, 200)
	retry := s.request("POST", path, a, q, 200)
	if first["id"] != retry["id"] || first["seq"] != retry["seq"] {
		t.Fatal("retry sent another nudge")
	}
	s.request("POST", path, b, q, 409)
	q["id"] = seed
	s.request("POST", path, a, q, 409)
	delete(q, "id")
	s.request("POST", path, a, q, 400)
	s.request("POST", path, a, obj{"couple": pair, "action": "send", "id": attachmentID(t), "text": "end"}, 200)
	read("chat.message")
	read("ldr.nudge")
	read("desk.changed")
	for range 2 {
		s.request("POST", "/ldr/nudge", a, nil, 200)
	}
	if rows := s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any); len(rows) != 4 {
		t.Fatal("legacy nudge changed")
	}
}
