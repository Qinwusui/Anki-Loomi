package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestTodoConsent checks the full route including invalidation-compatible write retries.
func TestTodoConsent(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	task := obj{"title": "准备出行", "steps": []obj{{"title": "证件"}}, "date": "2026-12-22", "time": "08:00", "zone": "UTC", "repeat": "Weekly"}
	change := obj{"id": uuid.NewString(), "couple": pair, "revision": 0, "action": "Save", "task": task}
	post := func(who, action string, rev, status int) {
		change["action"], change["revision"] = action, rev
		s.request("POST", "/todos", who, change, status)
	}
	read := func(who string) []any { return s.request("GET", "/todos", who, nil, 200)["items"].([]any) }
	post(a, "Save", 0, 200)
	post(a, "Save", 0, 200)
	task["date"] = "bad"
	post(b, "Save", 1, 400)
	task["date"] = "2026-12-22"
	delete(change, "task")
	post(a, "Assign", 1, 200)
	row := read(b)[0].(map[string]any)
	if row["requestedBy"] == "" || row["assignee"] != "" {
		t.Fatal("implicit assignment")
	}
	post(a, "Accept", 2, 403)
	post(b, "Decline", 2, 200)
	post(a, "Assign", 3, 200)
	post(b, "Accept", 4, 200)
	post(a, "Release", 5, 403)
	post(b, "Release", 5, 200)
	post(a, "Claim", 6, 200)
	post(b, "Claim", 7, 409)
	task["done"] = true
	change["task"] = task
	post(b, "Save", 7, 200)
	task["done"] = false
	post(a, "Save", 7, 409)
	if read(a)[0].(map[string]any)["task"].(map[string]any)["done"] != true {
		t.Fatal("lost completion")
	}
	post(a, "Save", 8, 200)
	delete(change, "task")
	post(b, "Delete", 9, 403)
	post(a, "Delete", 9, 200)
	if len(read(b)) != 0 {
		t.Fatal("deleted task visible")
	}
	change["task"] = task
	post(a, "Save", 0, 409)
	change["couple"] = "other"
	post(a, "Save", 0, 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	post(b, "Save", 0, 409)
}
