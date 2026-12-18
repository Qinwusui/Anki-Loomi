package httpapi

import (
	"github.com/google/uuid"
	"testing"
)

// TestHabitConsent checks actual invitation, server-authored identities and award replay.
func TestHabitConsent(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	id := uuid.NewString()
	cmd := obj{"couple": pair, "id": id, "rule": obj{"title": "阅读", "reward": "去公园", "zone": "UTC", "weekly": 2, "points": 4}}
	send := func(actor, action string, rev, status int) obj {
		cmd["action"], cmd["revision"] = action, rev
		return s.request("POST", "/habits", actor, cmd, status)
	}
	item := func(book obj) obj { return book["items"].([]any)[0].(map[string]any) }
	s.request("GET", "/habits", a, nil, 200)
	send(a, "Invite", 0, 200)
	cmd = obj{"couple": pair, "id": id}
	send(a, "Join", 1, 403)
	send(b, "Mark", 1, 409)
	row := item(send(b, "Join", 1, 200))
	cmd["date"] = row["start"]
	send(b, "Mark", 1, 409)
	book := send(b, "Mark", 2, 200)
	if book["available"] != float64(0) {
		t.Fatal("premature weekly credit")
	}
	send(b, "Mark", 3, 409)
	send(a, "Mark", 3, 200)
	send(a, "Pause", 4, 200)
	send(b, "Resume", 5, 409)
	send(a, "Resume", 5, 200)
	cmd["couple"] = "stale"
	send(a, "Pause", 6, 409)
	cmd = obj{"couple": pair, "id": uuid.NewString(), "rule": obj{"title": "散步", "zone": "UTC", "weekdays": []int{1, 2, 3, 4, 5, 6, 7}, "points": 3}}
	send(a, "Invite", 0, 200)
	send(b, "Decline", 7, 200)
	send(a, "Invite", 0, 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	send(a, "Invite", 0, 409)
}
