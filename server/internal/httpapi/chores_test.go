package httpapi

import (
	"github.com/google/uuid"
	"testing"
)

// TestChoreConsent checks that only the partner can commit a rotation and a new rate.
func TestChoreConsent(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	id := uuid.NewString()
	change := obj{"id": id, "couple": pair}
	send := func(user, action string, rev, status int) obj {
		change["revision"], change["action"] = rev, action
		return s.request("POST", "/chores", user, change, status)
	}
	read := func(user string) obj {
		return s.request("GET", "/chores", user, nil, 200)["items"].([]any)[0].(map[string]any)
	}
	change["title"], change["zone"], change["interval"], change["points"] = "整理", "UTC", 1, -2
	send(a, "Invite", 0, 400)
	change["points"] = 3
	send(a, "Invite", 0, 200)
	send(a, "Invite", 0, 409)
	change = obj{"id": id, "couple": pair}
	send(a, "Done", 1, 409)
	send(a, "Accept", 1, 403)
	send(b, "Accept", 1, 200)
	day := read(a)["start"]
	change["date"] = day
	send(b, "Done", 2, 403)
	send(a, "Swap", 2, 200)
	send(a, "Accept", 3, 403)
	send(b, "Accept", 3, 200)
	send(a, "Done", 4, 403)
	send(b, "Skip", 4, 200)
	send(b, "Done", 5, 200)
	send(b, "Done", 5, 409)
	send(b, "Done", 6, 409)
	send(a, "Undo", 6, 403)
	change["points"] = 9
	send(b, "Propose", 6, 200)
	if read(a)["points"] != float64(3) {
		t.Fatal("unilateral rule")
	}
	send(b, "Accept", 7, 403)
	send(a, "Accept", 7, 200)
	send(b, "Undo", 8, 200)
	send(b, "Done", 9, 200)
	item := read(a)
	entries := item["entries"].([]any)
	if len(entries) != 4 || item["points"] != float64(9) {
		t.Fatal("missing history")
	}
	for i, want := range []float64{0, 3, -3, 3} {
		e := entries[i].(map[string]any)
		if e["date"] != day || e["delta"] != want || e["rule"] != float64(2) || e["actor"] == item["owner"] {
			t.Fatal("wrong snapshot")
		}
	}
	send(a, "Propose", 10, 409)
	change["points"] = 7
	send(a, "Propose", 10, 200)
	send(b, "Decline", 11, 200)
	send(b, "End", 12, 200)
	send(b, "Undo", 13, 409)
	change["couple"] = "other"
	send(a, "Invite", 0, 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	send(a, "Invite", 0, 409)
}
