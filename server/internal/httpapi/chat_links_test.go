package httpapi

import (
	"strings"
	"testing"

	"github.com/google/uuid"
)

// A reference cannot unlock another couple's data or persist an original, deleted record.
func TestChatLinks(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	stranger := token(s.login("another"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	base := "/chat/links?couple=" + cid + "&source="
	s.request("GET", base+"wish", stranger, nil, 403)
	s.request("GET", base+"invalid", a, nil, 400)
	for _, source := range []string{"wish", "guestbook", "post", "question", "photo", "album", "place", "anniversary", "transaction"} {
		s.request("GET", base+source, b, nil, 200)
	}
	s.request("POST", "/ldr/footprints", a, obj{"title": "Park", "latitude": 25, "longitude": 121}, 200)
	place := s.request("GET", base+"place", b, nil, 200)["rows"].([]any)[0].(map[string]any)
	if place["latitude"] != nil || place["longitude"] != nil {
		t.Fatal("precise coordinates in footprint")
	}
	s.request("POST", "/ldr/daily", a, obj{"title": "question"}, 200)
	qid := s.request("GET", "/ldr/daily", a, nil, 200)["rows"].([]any)[0].(map[string]any)["id"]
	s.request("POST", "/ldr/daily", a, obj{"question_id": qid, "content": "answer"}, 200)
	if len(s.request("GET", base+"question", b, nil, 200)["rows"].([]any)) != 0 {
		t.Fatal("prematurely unlocked")
	}
	s.request("POST", "/ldr/daily", b, obj{"question_id": qid, "content": "response"}, 200)
	if len(s.request("GET", base+"question", b, nil, 200)["rows"].([]any)) != 1 {
		t.Fatal("answer missing")
	}
	entry := s.request("POST", "/plaza/guestbook", a, obj{"content": "sensitive source"}, 200)
	eid := entry["id"].(string)
	payload := obj{"couple": cid, "source": "guestbook", "id": eid, "request": uuid.NewString(), "caption": "caption"}
	s.request("POST", "/chat/links", stranger, payload, 403)
	s.request("POST", "/chat/links", a, payload, 200)
	s.request("POST", "/chat/links", a, payload, 200)
	payload["caption"] = "new caption"
	s.request("POST", "/chat/links", a, payload, 409)
	payload["caption"] = "caption"
	history := s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)
	if len(history) != 1 {
		t.Fatal("unexpected duplicate delivery")
	}
	msg := history[0].(map[string]any)
	raw := msg["bot_card"].(string)
	if !strings.Contains(raw, eid) || !strings.Contains(raw, "caption") || strings.Contains(raw, "sensitive source") {
		t.Fatal("unexpected stored reference")
	}
	s.request("POST", "/chat/messages/"+msg["id"].(string)+"/recall", a, nil, 200)
	s.request("POST", "/chat/links", a, payload, 409)
	s.request("DELETE", "/plaza/guestbook/"+eid, a, nil, 200)
	deleted := s.request("GET", base+"guestbook&id="+eid, b, nil, 200)["rows"].([]any)
	if len(deleted) != 0 {
		t.Fatal("deleted source available")
	}
	s.request("POST", "/chat/links", a, payload, 404)
}
