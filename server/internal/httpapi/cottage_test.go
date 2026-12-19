package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestCottage checks both members' views, the price lock and dropped receipt recovery.
func TestCottage(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	h := obj{"couple": pair, "id": uuid.NewString(), "action": "Invite", "rule": obj{"title": "阅读", "weekly": 1, "zone": "UTC", "points": 12}}
	s.request("POST", "/habits", a, h, 200)
	h["action"], h["revision"] = "Join", 1
	joined := s.request("POST", "/habits", b, h, 200)
	h["action"], h["revision"], h["date"] = "Mark", 2, joined["items"].([]any)[0].(map[string]any)["start"]
	initial := s.request("POST", "/habits", a, h, 200)
	cottage, ok := initial["cottage"].(map[string]any)
	if !ok || cottage["today"] == nil || cottage["catalog"] == nil {
		t.Fatal("missing cottage capability")
	}
	today := cottage["today"]
	rev := 3
	send := func(who, id string, order obj, status int) obj {
		t.Helper()
		out := s.request("POST", "/habits", who, obj{"action": "Cottage", "couple": pair, "revision": rev, "id": id, "cottage": order}, status)
		if status == 200 {
			rev++
		}
		return out
	}
	id := uuid.NewString()
	for _, bad := range []obj{
		{"kind": "Feed", "actor": "partner"}, {"kind": "Water", "price": 1}, {"kind": "Buy", "item": "unknown"},
		{"kind": "Buy", "item": "Lantern", "buyer": "a"}, {"kind": "Invent"},
	} {
		send(a, id, bad, 400)
	}
	send(a, id, obj{"kind": "Feed", "day": "1999-01-01"}, 409)
	feed := obj{"kind": "Feed", "day": today}
	send(a, id, feed, 200)
	send(a, uuid.NewString(), feed, 409)
	send(b, uuid.NewString(), feed, 200)
	send(b, uuid.NewString(), obj{"kind": "Water", "day": today}, 200)
	buy := obj{"kind": "Buy", "item": "Lantern", "price": 3, "pool": 0}
	send(a, uuid.NewString(), buy, 409) // plenty of personal points
	s.request("POST", "/habits", a, obj{"couple": pair, "id": uuid.NewString(), "action": "Give", "amount": 7, "revision": rev}, 200)
	rev++
	send(b, uuid.NewString(), buy, 409)
	buy["pool"], buy["price"] = 7, 2
	send(b, uuid.NewString(), buy, 409)
	buy["price"] = 3
	rev--
	send(b, uuid.NewString(), buy, 409)
	rev++
	id = uuid.NewString()
	send(b, id, buy, 200)
	rev--
	send(b, id, buy, 409)
	rev++
	buy["pool"] = 4
	send(a, uuid.NewString(), buy, 409)
	send(b, id, obj{"kind": "Buy", "item": "Flowers", "price": 4, "pool": 4}, 409)
	for who, want := range map[string]float64{a: 5, b: 0} {
		book := s.request("GET", "/habits", who, nil, 200)
		room := book["cottage"].(map[string]any)
		receipts := room["purchases"].([]any)
		buyer := receipts[0].(map[string]any)["actor"]
		viewer := book["coupons"].(map[string]any)["viewer"]
		if len(receipts) != 1 || (buyer == viewer) != (who == b) || book["pool"] != float64(4) || book["available"] != want ||
			book["revision"] != float64(rev) || len(room["care"].([]any)) != 3 {
			t.Fatal("wrong actor, debit or progress")
		}
	}
	send(a, uuid.NewString(), obj{"kind": "Buy", "item": "Flowers", "price": 4, "pool": 4}, 200)
	pair = "other"
	send(a, uuid.NewString(), feed, 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	send(b, uuid.NewString(), feed, 409)
}
