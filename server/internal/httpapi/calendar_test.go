package httpapi

import (
	"github.com/google/uuid"
	"testing"
)

// TestCalendarConsent exercises privacy, concurrency tokens, retry and revocation via HTTP.
func TestCalendarConsent(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	path := "/calendar"
	read := func(who string) []any { return s.request("GET", path, who, nil, 200)["items"].([]any) }
	plan := obj{"title": "夜班", "date": "2026-01-31", "start": "23:00", "end": "07:00", "zone": "Asia/Shanghai", "kind": "Shift", "rhythm": "Rotation", "rotation": "1100"}
	change := obj{"couple": cid, "id": uuid.NewString(), "revision": 0, "action": "Save", "plan": plan}
	post := func(who string, status int) { s.request("POST", path, who, change, status) }
	post(a, 200)
	post(a, 200)
	if len(read(a)) != 1 || len(read(b)) != 0 {
		t.Fatal("private event leaked or duplicated")
	}
	plan["title"] = "stale"
	post(a, 409)
	change["revision"] = 1
	post(b, 403)
	plan["rotation"] = "00"
	post(a, 400)
	plan["rotation"] = "1100"
	delete(change, "plan")
	change["action"] = "Accept"
	post(b, 403)
	change["action"] = "Invite"
	post(a, 200)
	if read(b)[0].(map[string]any)["status"] != "Pending" {
		t.Fatal("invite implicitly accepted")
	}
	change["revision"] = 2
	change["action"] = "Accept"
	post(a, 403)
	post(b, 200)
	post(b, 200)
	if read(b)[0].(map[string]any)["status"] != "Accepted" {
		t.Fatal("missing acceptance")
	}
	change["revision"] = 3
	change["action"] = "Save"
	change["plan"] = plan
	post(a, 409)
	delete(change, "plan")
	change["action"] = "Withdraw"
	post(a, 200)
	if len(read(b)) != 0 {
		t.Fatal("withdrawn event leaked")
	}
	change["action"] = "Accept"
	post(b, 409)
	change["revision"] = 4
	change["action"] = "Delete"
	post(a, 200)
	if len(read(a)) != 0 {
		t.Fatal("deleted event leaked")
	}
	change["couple"] = "other"
	post(a, 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	post(a, 409)
}
