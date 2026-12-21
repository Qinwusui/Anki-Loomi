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

// TestShoppingCheckout covers old clients, stale carts, rejection, lost replies and unlinking.
func TestShoppingCheckout(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	if s.request("GET", "/todos", a, nil, 200)["shopping"] != true {
		t.Fatal("missing capability")
	}
	account := func(user, currency string) any {
		return s.request("POST", "/finance/accounts", user, obj{"pool_type": "personal", "name": "wallet", "currency": currency}, 200)["id"]
	}
	mine, other, usd := account(a, "CNY"), account(b, "CNY"), account(a, "USD")
	post := func(user string, v obj, status int) obj { return s.request("POST", "/todos", user, v, status) }
	add := func(name string) obj {
		id := uuid.NewString()
		product := obj{"list": "market", "quantity": "0", "unit": "kg", "estimate": 250}
		task := obj{"title": name, "shopping": product}
		change := obj{"id": id, "couple": pair, "action": "Save", "task": task}
		post(a, change, 400)
		product["quantity"] = "1.25"
		post(a, change, 200)
		change["revision"] = 1
		delete(task, "shopping")
		post(b, change, 409)
		post(a, obj{"id": id, "couple": pair, "action": "Claim", "revision": 1}, 200)
		return obj{"id": id, "revision": 2}
	}
	x, y := add("apple"), add("pear")
	parts := []obj{{"amount": 100, "category": "fruit"}, {"amount": 101, "category": "food"}}
	checkout := obj{"order": uuid.NewString(), "items": []obj{x, y}, "account": mine, "seconds": 1797580000, "total": 202, "parts": parts}
	change := obj{"couple": pair, "action": "Checkout", "checkout": checkout}
	post(a, change, 400)
	checkout["total"] = 201
	post(b, change, 403)
	checkout["account"] = other
	post(a, change, 403)
	checkout["account"] = usd
	post(a, change, 400)
	checkout["account"] = mine
	y["revision"] = 1
	post(a, change, 409)
	y["revision"] = 2
	read := func() []any { return s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any) }
	if len(read()) != 0 {
		t.Fatal("partial charge")
	}
	result := post(a, change, 200)
	post(a, change, 409)
	if len(read()) != 2 {
		t.Fatal("duplicate charge")
	}
	for _, raw := range result["items"].([]any) {
		item := raw.(map[string]any)
		if item["task"].(map[string]any)["done"] != true || len(item["transactions"].([]any)) != 2 || item["order"] != checkout["order"] {
			t.Fatal("missing receipt")
		}
	}
	post(a, obj{"id": x["id"], "revision": 3, "couple": pair, "action": "Release"}, 409)
	s.request("DELETE", "/finance/transactions/"+read()[0].(map[string]any)["id"].(string), a, nil, 200)
	for _, raw := range s.request("GET", "/todos", b, nil, 200)["items"].([]any) {
		if len(raw.(map[string]any)["transactions"].([]any)) != 1 {
			t.Fatal("stale receipt")
		}
	}
}

// TestResolveCheckout fences late writes, checks receipts after deletion and validates expense links.
func TestResolveCheckout(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	acct := s.request("POST", "/finance/accounts", a, obj{"pool_type": "shared", "name": "x"}, 200)["id"]
	id := uuid.NewString()
	task := obj{"title": "tea", "shopping": obj{"list": "x", "unit": "bag", "quantity": "1"}}
	post := func(who string, in obj, status int) obj {
		in["couple"] = pair
		return s.request("POST", "/todos", who, in, status)
	}
	post(a, obj{"id": id, "action": "Save", "task": task}, 200)
	post(a, obj{"id": id, "revision": 1, "action": "Claim"}, 200)
	order := uuid.NewString()
	resolve := func(who string, status int) obj {
		return post(who, obj{"action": "ResolveCheckout", "id": order}, status)
	}
	stopped := resolve(a, 200)
	if stopped["resolved"] != order || stopped["committed"] == true {
		t.Fatal("missing cancellation fence")
	}
	cart := obj{"order": order, "items": []obj{{"id": id, "revision": 2}}, "seconds": 1800000000, "account": acct, "total": 3000, "parts": []obj{{"category": "tea", "amount": 3000}}}
	pay := func(status int) { post(a, obj{"action": "Checkout", "checkout": cart}, status) }
	pay(409)
	order = uuid.NewString()
	cart["order"] = order
	expense := func(who string, amount int) any {
		return s.request("POST", "/finance/transactions", who, obj{"account_id": acct, "tx_type": "expense", "amount_cents": amount, "category": "tea", "occurred_at": 1800000000}, 200)["id"]
	}
	cart["link"] = expense(b, 3000)
	pay(409)
	cart["link"] = expense(a, 1)
	pay(409)
	linked := expense(a, 3000)
	cart["link"] = linked
	pay(200)
	if len(s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any)) != 3 {
		t.Fatal("linked charge duplicated")
	}
	resolve(b, 403)
	post(a, obj{"action": "Delete", "id": id, "revision": 3}, 200)
	got := resolve(a, 200)
	if got["resolved"] != order || got["committed"] != true || got["receipt"].([]any)[0] != linked {
		t.Fatal("lost receipt")
	}
	s.request("DELETE", "/finance/transactions/"+linked.(string), a, nil, 200)
	got = resolve(a, 200)
	if got["committed"] != true || got["receipt"].([]any)[0] != "" {
		t.Fatal("stale receipt after undo")
	}
}
