package httpapi

import (
	"testing"

	"com.anki.loomi/server/internal/crypto"
)

// TestFinanceAIAdminAccounts verifies admin-only access and independent,
// idempotent switches, including a registered account with no active device.
func TestFinanceAIAdminAccounts(t *testing.T) {
	const path = "/admin/finance-ai"
	s := setup(t)
	admin := token(s.login("admin"))
	first, second := s.login("first"), s.login("second")
	id := first["user"].(map[string]any)["id"].(string)
	target := path + "/accounts/" + id
	on := obj{"test_mode": true}
	s.request("GET", path, "", nil, 401)
	s.request("GET", path, token(second), nil, 403)
	s.request("PUT", path, token(second), obj{"enabled": true, "paid_confirmed": true}, 403)
	s.request("PUT", target, token(first), on, 403)
	s.request("DELETE", "/devices/"+first["session_id"].(string), token(first), nil, 200)
	s.request("PUT", path+"/accounts/unknown", admin, on, 404)
	s.request("PUT", target, admin, obj{}, 400)
	s.request("PUT", target, admin, obj{"test_mode": true, "enabled": true}, 400)

	assertModes := func(want bool) {
		t.Helper()
		out := s.request("GET", path, admin, nil, 200)
		users := out["accounts"].([]any)
		if out["enabled"] != false || len(users) != 3 {
			t.Fatal("account edit changed global access or omitted an account")
		}
		found := false
		for _, item := range users {
			row := item.(map[string]any)
			selected := row["user_id"] == id
			if selected {
				found = row["email"] == "first@example.org"
			}
			if len(row) != 3 || row["test_mode"] != (selected && want) {
				t.Fatal("unexpected account details or another user's test mode changed")
			}
		}
		if !found {
			t.Fatal("missing offline user")
		}
	}
	assertModes(false)
	s.request("PUT", target, admin, on, 200)
	s.request("PUT", target, admin, on, 200)
	assertModes(true)
	s.request("PUT", target, admin, obj{"test_mode": false}, 200)
	assertModes(false)
}

// TestFinanceAIAdminConfirmation binds the administrator's confirmation to
// the active project key and keeps the existing decision service independent.
func TestFinanceAIAdminConfirmation(t *testing.T) {
	const path = "/admin/finance-ai"
	s := setup(t)
	admin := token(s.login("admin"))
	enable := obj{"enabled": true, "paid_confirmed": true}
	assertAccess := func(enabled, configured bool) {
		t.Helper()
		out := s.request("GET", path, admin, nil, 200)
		if len(out) != 3 || out["enabled"] != enabled || out["key_configured"] != configured {
			t.Fatal("incorrect paid access status or unexpected configuration details exposed")
		}
	}
	assertAccess(false, false)
	s.request("PUT", path, admin, enable, 400)
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": crypto.Opaque()}, 200)
	s.request("PUT", path, admin, obj{"enabled": true}, 400)
	s.request("PUT", path, admin, obj{"enabled": true, "paid_confirmed": false}, 400)
	assertAccess(false, true)
	s.request("PUT", path, admin, enable, 200)
	s.request("PUT", path, admin, obj{}, 400)
	assertAccess(true, true)
	s.request("PUT", "/admin/settings", admin, obj{"turn_port": 3480}, 200)
	assertAccess(true, true)
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": crypto.Opaque()}, 200)
	assertAccess(false, true)
	s.request("PUT", path, admin, enable, 200)
	assertAccess(true, true)
	s.request("PUT", path, admin, obj{"enabled": false}, 200)
	assertAccess(false, true)
	if s.request("GET", "/admin/settings", admin, nil, 200)["decision_enabled"] != false {
		t.Fatal("enabling finance analysis changed the existing decision service")
	}
}
