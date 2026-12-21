package httpapi

import (
	"github.com/google/uuid"
	"testing"
)

// TestAssetJournal exercises the old account contract, ownership, retry and rejection paths.
func TestAssetJournal(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	account := s.request("POST", "/finance/accounts", a, obj{"pool_type": "personal", "name": "银行", "balance_cents": 5000}, 200)
	shared := s.request("POST", "/finance/accounts", a, obj{"pool_type": "shared", "name": "共同"}, 200)
	path := "/finance/assets"
	couple := account["couple_id"]
	id := account["id"].(string)
	trade := obj{"id": uuid.NewString(), "action": "Buy", "instrument": "Fund", "name": "组合", "units": 10000, "amount": 200, "date": "2026-12-02"}
	change := obj{"couple": couple, "account": id, "revision": 0, "entries": []obj{trade}}
	s.request("POST", path, b, change, 403)
	s.request("POST", path, a, change, 200)
	s.request("POST", path, a, change, 200)
	got := s.request("GET", path, b, nil, 200)
	if got["couple"] != couple || len(got["books"].(map[string]any)[id].([]any)) != 1 {
		t.Fatal("retry duplicated or hidden")
	}
	s.request("DELETE", "/finance/accounts/"+id, a, nil, 409)
	trade["id"] = uuid.NewString()
	s.request("POST", path, a, change, 409)
	change["revision"] = 1
	trade["action"] = "Sell"
	trade["units"] = 10001
	s.request("POST", path, a, change, 400)
	trade["units"] = 10000
	trade["date"] = "2026-02-29"
	s.request("POST", path, a, change, 400)
	trade["date"] = "2026-12-03"
	s.request("POST", path, a, change, 200)
	change["account"] = shared["id"]
	change["revision"] = 0
	change["entries"] = []obj{{"id": uuid.NewString(), "action": "Classify", "kind": "Bank"}}
	s.request("POST", path, b, change, 200)
	change["couple"] = "different"
	s.request("POST", path, a, change, 409)
	old := s.request("GET", "/finance/accounts", a, nil, 200)["rows"].([]any)
	if old[0].(map[string]any)["balance_cents"] != float64(5000) {
		t.Fatal("trade touched ledger")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("POST", path, b, change, 409)
}
