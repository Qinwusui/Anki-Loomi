package httpapi

import (
	"context"
	"net/http"
	"reflect"
	"time"

	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"

	"encoding/json"
	"strings"
	"testing"
)

// TestQuizPrivacy exercises real session authorization, retries and both projections.
func TestQuizPrivacy(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	call := func(who string, in obj, code int) obj {
		t.Helper()
		in["couple"] = pair
		return s.request("POST", "/quiz", who, in, code)
	}
	read := obj{"action": "Read"}
	call(c, read, 403)
	s.request("POST", "/quiz", a, obj{"action": "Read", "couple": "other"}, 403)
	call(a, obj{"action": "Answer", "actor": "b", "answer": "secret"}, 400)
	call(a, obj{"action": "Invite", "kind": "Truth", "question": "  "}, 400)
	call(a, obj{"action": "Invite", "kind": "Fake", "question": "why"}, 400)
	invite := obj{"action": "Invite", "kind": "Truth", "question": "why"}
	first := func(view obj) obj {
		t.Helper()
		return view["rounds"].([]any)[0].(map[string]any)
	}
	id := first(call(a, invite, 200))["id"]
	call(a, invite, 409)
	checkHidden := func(view obj) {
		t.Helper()
		raw, err := json.Marshal(view)
		if err != nil || strings.Contains(string(raw), "secret") || strings.Contains(string(raw), "answers") {
			t.Fatal("leaked answer")
		}
	}
	one := obj{"action": "Answer", "id": id, "answer": "secret A"}
	two := obj{"action": "Answer", "id": id, "answer": "secret B"}
	checkHidden(call(a, one, 200))
	checkHidden(call(a, two, 409))
	for _, who := range []string{a, b} {
		v := call(who, read, 200)
		checkHidden(v)
		if first(v)["submitted"] != (who == a) || first(v)["invited"] != (who == b) {
			t.Fatal("wrong viewer")
		}
	}
	skip := obj{"action": "Skip", "id": id}
	checkHidden(call(b, skip, 200))
	checkHidden(call(a, one, 409))
	checkHidden(call(b, two, 409))
	for _, who := range []string{a, b} {
		v := call(who, read, 200)
		checkHidden(v)
		if first(v)["phase"] != "Skipped" || first(v)["submitted"] != false {
			t.Fatal("skip did not clear turn")
		}
	}
	invite["revision"] = 3
	next := first(call(b, invite, 200))["id"]
	call(a, skip, 409)
	two["id"], one["id"] = next, next
	checkHidden(call(b, two, 200))
	call(a, one, 200)
	call(b, obj{"action": "Skip", "id": next}, 409)
	checkHidden(call(a, one, 409))
	invite["revision"] = 6
	call(a, invite, 200)
	for _, who := range []string{a, b} {
		v := call(who, read, 200)
		previous := v["rounds"].([]any)[1].(map[string]any)
		answers := previous["answers"].(map[string]any)
		if previous["phase"] != "Revealed" || (answers["mine"] == "secret A") != (who == a) || (answers["partner"] == "secret B") != (who == a) {
			t.Fatal("lost result")
		}
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	call(a, read, 403)
	call(b, read, 403)
}

// TestQuizInvalidation makes the socket consume one ordinary chat message first
// so the subscription is live before checking the two private changes.
func TestQuizInvalidation(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	daily := s.request("GET", "/ldr/daily", b, nil, 200)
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
	out := s.request("POST", "/quiz", a, obj{"couple": pair, "action": "Invite", "kind": "Match", "question": "private question"}, 200)
	id := out["rounds"].([]any)[0].(map[string]any)["id"]
	s.request("POST", "/quiz", a, obj{"couple": pair, "action": "Answer", "id": id, "answer": "private answer"}, 200)
	for range 2 {
		var event ws.Event
		check(t, wsjson.Read(ctx, client, &event))
		if event.Type != "quiz.changed" || event.Couple != pair || event.Data != nil {
			t.Fatal("leaked event or wrong audience")
		}
	}
	if len(s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)) != 1 ||
		!reflect.DeepEqual(s.request("GET", "/ldr/daily", b, nil, 200), daily) {
		t.Fatal("quiz leaked to chat or daily questions")
	}
}
