package httpapi

import (
	"github.com/google/uuid"
	"testing"
)

// TestJarTransfers checks attribution, revision, repeated links and rollback at the HTTP boundary.
func TestJarTransfers(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	acct := func(name, currency string) obj {
		return s.request("POST", "/finance/accounts", a, obj{"pool_type": "shared", "name": name, "currency": currency}, 200)
	}
	x, y := acct("x", "CNY"), acct("y", "CNY")
	tx := func(user string, src, dst obj, amount int) obj {
		return s.request("POST", "/finance/transactions", user, obj{"account_id": src["id"], "to_account_id": dst["id"], "tx_type": "transfer", "amount_cents": amount}, 200)
	}
	pay, out := tx(a, x, y, 500), tx(b, y, x, 300)
	fx := tx(a, acct("e", "EUR"), acct("f", "EUR"), 500)
	path := "/finance/jars"
	push := func(token string, rev, status int, items ...obj) obj {
		return s.request("POST", path, token, obj{"couple": x["couple_id"], "revision": rev, "items": items}, status)
	}
	jar := uuid.NewString()
	open := obj{"id": jar, "kind": "Open", "currency": "CNY", "user": pay["operator_id"], "name": "旅行", "amount": 900}
	add := obj{"id": uuid.NewString(), "kind": "Deposit", "user": pay["operator_id"], "jar": jar, "transfer": pay["id"], "amount": 500}
	take := obj{"id": uuid.NewString(), "kind": "Withdraw", "user": out["operator_id"], "jar": jar, "transfer": out["id"], "amount": 300}
	push(b, 0, 403, open)
	push(a, 0, 200, open)
	push(b, 1, 409, take)
	add["transfer"] = fx["id"]
	push(a, 1, 400, add)
	add["transfer"] = pay["id"]
	add["user"] = out["operator_id"]
	push(b, 1, 403, add)
	add["user"] = pay["operator_id"]
	add["amount"] = 501
	push(a, 1, 400, add)
	add["amount"] = 500
	push(a, 1, 200, add)
	push(a, 1, 409, add)
	add["id"] = uuid.NewString()
	push(a, 2, 409, add)
	push(b, 2, 200, take)
	del := "/finance/transactions/" + pay["id"].(string)
	s.request("DELETE", del, a, nil, 409)
	undo := obj{"kind": "Unlink", "id": uuid.NewString(), "user": pay["operator_id"], "transfer": pay["id"], "jar": jar}
	push(a, 3, 409, undo)
	push(b, 3, 200, obj{"kind": "Unlink", "id": uuid.NewString(), "user": out["operator_id"], "transfer": out["id"], "jar": jar})
	push(a, 4, 200, undo)
	s.request("DELETE", del, a, nil, 200)
	got := s.request("GET", path, b, nil, 200)
	if len(got["items"].([]any)) != 1 || len(got["history"].([]any)) != 5 {
		t.Fatal("stale transfer")
	}
	open["id"] = uuid.NewString()
	open["currency"] = "EUR"
	add["jar"] = open["id"]
	add["transfer"] = fx["id"]
	push(a, 5, 200, open, add)
	rows := s.request("GET", "/finance/accounts", b, nil, 200)["rows"].([]any)
	if rows[0].(map[string]any)["balance_cents"] != float64(300) {
		t.Fatal("jar moved funds")
	}
}
