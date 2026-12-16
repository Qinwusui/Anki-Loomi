package httpapi

import (
	"com.anki.loomi/server/internal/crypto"
	"testing"
)

// TestDecisionWorkflow uses two isolated users and deliberately leaves external calls disabled.
func TestDecisionWorkflow(t *testing.T) {
	s := setup(t)
	admin := token(s.login("admin"))
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	s.request("POST", "/admin/decision/test", a, nil, 403)
	key := crypto.Opaque()
	out := s.request("PUT", "/admin/settings", admin, obj{"decision_key": key}, 200)
	if out["decision_key"] != nil || out["decision_enabled"] != false {
		t.Fatal("default or secret")
	}
	cfg, e := s.db.Load(t.Context())
	check(t, e)
	if cfg.DecisionKey != key {
		t.Fatal("missing encrypted key")
	}
	r := s.request("POST", "/admin/decision/demo", admin, nil, 200)
	if r["score"] != float64(84) {
		t.Fatal("bad demo")
	}
	path := "/decisions"
	first := s.request("POST", path, a, obj{"action": "create", "couple": cid, "title": "周末", "options": []string{"A", "B"}}, 200)
	id := first["current"].(map[string]any)["id"]
	vote := obj{"action": "submit", "couple": cid, "id": id, "version": 1, "vote": obj{"ratings": []int{2, 0}, "note": "private", "consent": true}}
	s.request("POST", path, a, vote, 200)
	s.request("POST", path, a, vote, 409)
	view := s.request("GET", path+"?couple="+cid, b, nil, 200)
	if view["current"].(map[string]any)["mine"] != nil || view["available"] != false {
		t.Fatal("private ballot")
	}
	vote["version"] = 2
	result := s.request("POST", path, b, vote, 200)["current"].(map[string]any)
	if result["mode"] != "rules" || result["choice"] != float64(0) {
		t.Fatal("offline ranking")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("GET", path+"?couple="+cid, b, nil, 403)
}
