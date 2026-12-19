package httpapi

import (
	"testing"
	"time"
)

// TestDuoFocus checks real HTTP authorization and interaction with legacy personal focus.
func TestDuoFocus(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	request := func(user, action string, key any, code int) obj {
		return s.request("POST", "/focus/duo", user, obj{"action": action, "couple": cid, "key": key, "minutes": 25, "title": "阅读"}, code)
	}
	request(c, "Read", "", 403)
	s.request("POST", "/focus/duo", a, obj{"action": "Read", "couple": "wrong"}, 403)
	read := func(user string) obj { return request(user, "Read", "", 200) }
	key := read(a)["key"]
	old := request(a, "Invite", key, 200)["key"]
	request(a, "Accept", old, 403)
	if read(b)["invite"] == nil {
		t.Fatal("missing consent")
	}
	s.request("POST", "/focus/start", b, obj{"title": "read", "ends_at": time.Now().Unix() + 1000}, 200)
	busy := read(a)
	if busy["invite"] != nil || len(busy["active"].([]any)) != 1 {
		t.Fatal("personal must clear invitation")
	}
	request(a, "Invite", busy["key"], 409)
	s.request("POST", "/focus/stop", b, nil, 200)
	request(b, "Accept", old, 409)
	request(a, "Invite", busy["key"], 409)
	pending := request(a, "Invite", read(a)["key"], 200)
	result := request(b, "Accept", pending["key"], 200)
	if len(result["active"].([]any)) != 2 || result["mode"] != "Together" {
		t.Fatal("missing timers")
	}
	request(b, "Decline", pending["key"], 409)
	// A legacy stop carries no timer ID. It can never target a duo, even after continuation.
	checkLegacy := func(actor, mode string, timer any) {
		s.request("POST", "/focus/stop", actor, nil, 409)
		s.request("POST", "/focus/start", actor, obj{"title": "late", "ends_at": time.Now().Unix() + 1000}, 409)
		current := read(actor)
		if current["mode"] != mode || current["mine"] != timer {
			t.Fatal("legacy operation changed duo")
		}
	}
	mine := read(a)["mine"]
	checkLegacy(a, "Together", mine)
	request(a, "Stop", mine, 200)
	checkLegacy(b, "Choice", result["mine"])
	request(b, "Continue", result["mine"], 200)
	checkLegacy(b, "Solo", result["mine"])
	request(b, "Stop", result["mine"], 200)
	current := request(b, "Start", read(b)["key"], 200)
	checkLegacy(b, "Solo", current["mine"])
	request(b, "Stop", current["mine"], 200)
	s.request("POST", "/focus/start", b, obj{"title": "legacy", "ends_at": time.Now().Unix() + 1000}, 200)
	s.request("POST", "/focus/stop", b, nil, 200)
	request(b, "Accept", request(a, "Invite", read(a)["key"], 200)["key"], 200)
	s.request("POST", "/couple/unbind", a, nil, 200)
	request(a, "Read", "", 403)
	s.request("POST", "/couple/unbind/cancel", a, nil, 200)
	if len(read(b)["active"].([]any)) != 0 {
		t.Fatal("stale focus after cooling")
	}
}
