package httpapi

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestMomentPrivacy protects the pair guard, per-member ownership and cooling period.
func TestMomentPrivacy(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	post := func(user, action string, fields obj, status int) obj {
		if fields == nil {
			fields = obj{}
		}
		fields["action"] = action
		if fields["couple"] == nil {
			fields["couple"] = pair
		}
		return s.request("POST", "/ldr/moment", user, fields, status)
	}
	post(c, "get", nil, 403)
	post(a, "pat", obj{"couple": "stale"}, 403)
	post(a, "share", obj{"mood": "   "}, 400)
	post(a, "share", obj{"mood": "x", "hours": -1}, 400)
	post(a, "receive", nil, 400)
	post(a, "share", obj{"mood": "开心", "company": "散步"}, 200)
	out := post(b, "get", nil, 200)
	partner := out["partner"].(map[string]any)
	if partner["mood"] != "开心" || partner["company"] != "散步" || out["mine"] != nil || partner["expires"].(float64)-out["now"].(float64) < 14390 {
		t.Fatal("bad projection")
	}
	post(b, "clear", nil, 200)
	if post(a, "get", nil, 200)["mine"] == nil {
		t.Fatal("partner cleared my mood")
	}
	post(a, "clear", nil, 200)
	if post(b, "get", nil, 200)["partner"] != nil {
		t.Fatal("clear ignored")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	post(b, "get", nil, 403)
	post(a, "pat", nil, 409)
}

// TestPatLive checks negotiation, online-only dispatch, opt-out, deduplication and legacy history.
func TestPatLive(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	post := func(user, action string, fields obj, status int) obj {
		if fields == nil {
			fields = obj{}
		}
		fields["action"], fields["couple"] = action, pair
		return s.request("POST", "/ldr/moment", user, fields, status)
	}
	if post(a, "pat", nil, 200)["pat"] != "unavailable" {
		t.Fatal("offline")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	connect := func(version string) *websocket.Conn {
		conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}, "X-Loomi-Pat": {version}}})
		check(t, err)
		t.Cleanup(func() { check(t, conn.CloseNow()) })
		check(t, wsjson.Write(ctx, conn, ws.Event{Type: "ping"}))
		var reply ws.Event
		check(t, wsjson.Read(ctx, conn, &reply))
		if reply.Type != "pong" {
			t.Fatal("unexpected replay")
		}
		return conn
	}
	connect("")
	if post(a, "pat", nil, 200)["pat"] != "unavailable" {
		t.Fatal("legacy")
	}
	conn := connect("1")
	post(b, "receive", obj{"enabled": false}, 200)
	if post(a, "pat", nil, 200)["pat"] != "unavailable" {
		t.Fatal("disabled")
	}
	post(b, "receive", obj{"enabled": true}, 200)
	if post(a, "pat", nil, 200)["pat"] != "submitted" {
		t.Fatal("live")
	}
	post(a, "pat", nil, 429)
	var ev ws.Event
	for range 3 {
		check(t, wsjson.Read(ctx, conn, &ev))
		if ev.Type == "moment.pat" {
			break
		}
	}
	if ev.Type != "moment.pat" || ev.Couple != pair || ev.Data == nil {
		t.Fatal("no live ticket")
	}
	ticket := obj{"ticket": ev.Data}
	if post(a, "claim", ticket, 200)["pat"] == "accepted" {
		t.Fatal("wrong recipient")
	}
	confirmation := post(b, "claim", ticket, 200)
	if confirmation["pat"] != "accepted" || confirmation["pat_expires"] == nil || confirmation["pat_expires"].(float64) <= confirmation["now"].(float64) || post(b, "claim", ticket, 200)["pat"] == "accepted" {
		t.Fatal("missing deadline or duplicate acceptance")
	}
	connect("1")
	if len(s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)) != 0 {
		t.Fatal("pat entered chat")
	}
}
