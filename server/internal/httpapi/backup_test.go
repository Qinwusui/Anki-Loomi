package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestDraftHistory verifies active-pair checks and historical use even after the visible item is gone.
func TestDraftHistory(t *testing.T) {
	s := setup(t)
	one, two := s.login("a"), s.login("b")
	a, b, c := token(one), token(two), token(s.login("c"))
	viewers := map[string]any{a: one["user"].(map[string]any)["id"], b: two["user"].(map[string]any)["id"]}
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	const path = "/backup/drafts"
	fresh, id := uuid.NewString(), uuid.NewString()
	probe := func(actor, kind string, used bool) {
		t.Helper()
		out := s.request("POST", path, actor, obj{"couple": pair, "kind": kind, "ids": []string{fresh, id}}, 200)
		available := out["unused"].([]any)
		if len(out) != 4 || out["couple"] != pair || out["kind"] != kind || out["viewer"] != viewers[actor] ||
			len(available) < 1 || available[0] != fresh || (len(available) == 1) != used {
			t.Fatal("invalid draft history response")
		}
	}
	s.request("POST", path, "", obj{"couple": pair, "kind": "todos", "ids": []string{id}}, 401)
	probe(a, "calendar", false)
	for _, bad := range []obj{
		{"couple": pair, "kind": "calendar", "ids": []string{id, id}},
		{"couple": pair, "kind": "desk", "ids": []string{id}, "text": "private"},
		{"couple": pair, "kind": "unknown", "ids": []string{id}},
		{"couple": pair, "kind": "desk", "ids": []string{"invalid"}},
		{"couple": pair, "kind": "todos", "ids": make([]string, 257)},
	} {
		s.request("POST", path, a, bad, 400)
	}
	s.request("POST", path, c, obj{"couple": pair, "kind": "todos", "ids": []string{id}}, 403)
	s.request("POST", path, a, obj{"couple": uuid.NewString(), "kind": "todos", "ids": []string{id}}, 403)
	s.request("POST", "/calendar", a, obj{"couple": pair, "id": id, "action": "Save", "plan": obj{
		"title": "private", "date": "2026-12-25", "start": "12:00", "end": "13:00", "zone": "UTC", "kind": "Event", "rhythm": "Once"}}, 200)
	probe(a, "calendar", true)
	probe(b, "calendar", false)
	s.request("POST", "/calendar", a, obj{"couple": pair, "id": id, "action": "Delete", "revision": 1}, 200)
	probe(a, "calendar", true)
	probe(b, "calendar", false)
	s.request("POST", "/todos", a, obj{"couple": pair, "id": id, "action": "Save", "task": obj{"title": "milk"}}, 200)
	s.request("POST", "/todos", a, obj{"couple": pair, "id": id, "action": "Delete", "revision": 1}, 200)
	probe(a, "todos", true)
	s.request("POST", "/chores", a, obj{"couple": pair, "id": id, "action": "Invite", "title": "task", "zone": "UTC", "interval": 1}, 200)
	s.request("POST", "/chores", b, obj{"couple": pair, "id": id, "action": "Decline", "revision": 1}, 200)
	probe(a, "chores", true)
	s.request("POST", "/ldr/notes", a, obj{"couple": pair, "id": id, "action": "send", "text": "private"}, 200)
	s.request("POST", "/ldr/notes", a, obj{"couple": pair, "id": id, "action": "withdraw"}, 200)
	probe(a, "desk", true)
	probe(b, "desk", false)
	s.request("POST", "/couple/unbind", a, obj{}, 200)
	s.request("POST", path, b, obj{"couple": pair, "kind": "desk", "ids": []string{id}}, 403)
}
