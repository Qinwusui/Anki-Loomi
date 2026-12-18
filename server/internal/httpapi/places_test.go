package httpapi

import "testing"

// TestPlaces checks operator consent, revisions, removal, and automatic cleanup on deletion.
func TestPlaces(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	acct := s.request("POST", "/finance/accounts", a, obj{"pool_type": "shared", "name": "one", "currency": "CNY"}, 200)
	tx := func(kind string) obj {
		return s.request("POST", "/finance/transactions", a, obj{"account_id": acct["id"], "tx_type": kind, "amount_cents": 500}, 200)
	}
	pay, income := tx("expense"), tx("income")
	const path = "/finance/places"
	push := func(user string, row obj, revision int, label string, status int) {
		s.request("POST", path, user, obj{"couple": acct["couple_id"], "transaction": row["id"], "revision": revision, "label": label}, status)
	}
	read := func() []any { return s.request("GET", path, b, nil, 200)["items"].([]any) }
	if len(read()) != 0 {
		t.Fatal("non-empty")
	}
	push(b, pay, 0, "other", 403)
	push(a, income, 0, "skip", 400)
	push(a, pay, 0, "  ", 400)
	push(a, pay, 0, "shop", 200)
	if got := read(); len(got) != 1 || got[0].(map[string]any)["label"] != "shop" {
		t.Fatal("not shared")
	}
	push(a, pay, 0, "other", 409)
	push(b, pay, 1, "", 403)
	push(a, pay, 1, "", 200)
	if got := read(); len(got) != 1 || got[0].(map[string]any)["label"] != "" {
		t.Fatal("still visible")
	}
	push(a, pay, 0, "replay", 409)
	push(a, pay, 2, "home", 200)
	s.request("DELETE", "/finance/transactions/"+pay["id"].(string), a, nil, 200)
	if len(read()) != 0 {
		t.Fatal("not cleared")
	}
	push(a, pay, 3, "orphan", 409)
}
