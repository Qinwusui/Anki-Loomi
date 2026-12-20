package httpapi

import (
	"context"
	"net/http"
	"strings"
	"time"

	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
	"testing"
)

// TestLines exercises authenticated reads, strict turn order, duplicate requests,
// both undo depths, a pending request restored on reconnect and a final win.
func TestLines(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	call := func(uid string, in obj, code int) obj {
		t.Helper()
		in["couple"] = pair
		return s.request("POST", "/lines", uid, in, code)
	}
	read := obj{"action": "Read"}
	call(c, read, 403)
	s.request("POST", "/lines", a, obj{"action": "Read", "couple": "wrong"}, 403)
	call(a, obj{"action": "Read", "actor": "b"}, 400)
	call(a, obj{"action": "Invite", "kind": "Three", "mode": "Local"}, 400)
	invite := obj{"action": "Invite", "kind": "Three", "mode": "Live"}
	round := func(view obj) obj { return view["round"].(map[string]any) }
	r := round(call(a, invite, 200))
	id := r["id"]
	if id == nil || r["first"] != true || r["phase"] != "Invited" || round(call(b, read, 200))["first"] != false {
		t.Fatal("wrong seats")
	}
	call(a, invite, 409)
	act := func(who string, rev int, action string, code int, cell ...int) {
		t.Helper()
		q := obj{"action": action, "revision": rev, "id": id}
		if len(cell) > 0 {
			q["cell"] = cell[0]
		}
		v := call(who, q, code)
		if code == 200 && v["revision"] != float64(rev+1) {
			t.Fatal("missing revision")
		}
	}
	act(a, 1, "Accept", 409)
	act(a, 1, "Play", 409, 0)
	act(b, 1, "Accept", 200)
	act(b, 2, "Play", 409, 1)
	act(a, 2, "Play", 400)
	act(a, 2, "Play", 400, -1)
	act(a, 2, "Play", 400, 9)
	act(a, 2, "Undo", 409)
	act(a, 2, "Play", 200, 0)
	act(a, 2, "Play", 409, 0)
	act(b, 3, "Undo", 409)
	act(b, 3, "Play", 409, 0)
	act(b, 3, "Play", 200, 3)
	act(a, 4, "Undo", 200)
	act(a, 5, "Approve", 409)
	act(a, 5, "Play", 409, 2)
	d := round(call(b, read, 200))
	if d["undo"] != true || len(d["moves"].([]any)) != 2 {
		t.Fatal("request lost")
	}
	act(b, 5, "Reject", 200)
	act(b, 5, "Approve", 409)
	act(a, 6, "Undo", 200)
	act(b, 7, "Approve", 200)
	act(b, 7, "Approve", 409)
	if len(round(call(a, read, 200))["moves"].([]any)) != 0 {
		t.Fatal("two moves not removed")
	}
	act(a, 8, "Play", 200, 0)
	act(b, 9, "Play", 200, 4)
	act(b, 10, "Undo", 200)
	act(a, 11, "Approve", 200)
	if len(round(call(b, read, 200))["moves"].([]any)) != 1 {
		t.Fatal("last move retained")
	}
	act(b, 12, "Play", 200, 3)
	act(a, 13, "Play", 200, 1)
	act(b, 14, "Play", 200, 4)
	act(a, 15, "Play", 200, 2)
	act(b, 16, "Play", 409, 5)
	act(b, 16, "Undo", 409)
	if round(call(b, read, 200))["phase"] != "FirstWon" {
		t.Fatal("lost result")
	}
	invite["mode"], invite["revision"] = "Async", 16
	newer := round(call(b, invite, 200))
	act(a, 17, "Accept", 409)
	id = newer["id"]
	act(a, 17, "Decline", 200)
	s.request("POST", "/couple/unbind", a, nil, 200)
	call(b, read, 403)
}

// TestLinesInvalidation checks actual WebSocket delivery after subscription.
func TestLinesInvalidation(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	msgID, err := uuid.NewV7()
	check(t, err)
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": msgID.String(), "msg_type": "text", "content_md": "hello"}, 200)
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	client, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws?last_seq=0", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	defer func() { check(t, client.CloseNow()) }()
	var chat ws.Event
	check(t, wsjson.Read(ctx, client, &chat))
	if chat.Type != "chat.message" {
		t.Fatal("missing initial message")
	}
	s.request("POST", "/lines", a, obj{"couple": pair, "action": "Invite", "kind": "Five", "mode": "Live"}, 200)
	var event ws.Event
	check(t, wsjson.Read(ctx, client, &event))
	if event.Type != "lines.changed" || event.Couple != pair || event.Data != nil {
		t.Fatal("private details or wrong audience")
	}
}
