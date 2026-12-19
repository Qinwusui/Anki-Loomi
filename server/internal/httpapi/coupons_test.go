package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestCouponConsent exercises approval, gifting and both irreversible outcomes using real tokens.
func TestCouponConsent(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	h := obj{"couple": pair, "id": uuid.NewString(), "action": "Invite", "rule": obj{"title": "阅读", "weekly": 1, "zone": "UTC", "points": 7}}
	s.request("POST", "/habits", a, h, 200)
	h["action"], h["revision"] = "Join", 1
	joined := s.request("POST", "/habits", b, h, 200)
	h["action"], h["revision"], h["date"] = "Mark", 2, joined["items"].([]any)[0].(map[string]any)["start"]
	s.request("POST", "/habits", a, h, 200)
	rule, ticket := uuid.NewString(), uuid.NewString()
	rev := 3
	send := func(who, id, kind string, status int) obj {
		t.Helper()
		op := obj{"kind": kind}
		if kind == "Propose" {
			op["title"], op["cost"] = "周末早餐", 5
		}
		if kind == "Buy" {
			op["ruleId"] = rule
		}
		cmd := obj{"couple": pair, "revision": rev, "id": id, "action": "Coupon", "coupon": op}
		v := s.request("POST", "/habits", who, cmd, status)
		if status == 200 {
			rev++
		}
		return v
	}
	checkBalance := func(who string, want int) {
		t.Helper()
		book := s.request("GET", "/habits", who, nil, 200)
		if book["available"] != float64(want) || book["pool"] != float64(0) || book["revision"] != float64(rev) {
			t.Fatal("wrong personal balance or pool")
		}
	}
	// An order cannot choose its own price, actor or outcome. Invalid requests retain the revision.
	for _, bad := range []obj{
		{"kind": "Propose", "title": " ", "cost": 1},
		{"kind": "Propose", "title": "早餐", "cost": -1},
		{"kind": "Buy", "ruleId": rule, "cost": 1},
		{"kind": "Buy", "ruleId": rule, "buyer": "other"},
		{"kind": "ConfirmRefund", "state": "Refunded"},
		{"kind": "unknown"},
	} {
		s.request("POST", "/habits", a, obj{"couple": pair, "revision": rev, "id": ticket, "action": "Coupon", "coupon": bad}, 400)
	}
	rejected := uuid.NewString()
	send(a, rejected, "Propose", 200)
	send(b, rejected, "Close", 200)
	send(a, rejected, "Propose", 409)
	send(b, rejected, "Approve", 409)
	send(a, rule, "Propose", 200)
	send(a, rule, "Approve", 403)
	send(a, ticket, "Buy", 409)
	send(b, rule, "Approve", 200)
	send(b, ticket, "Buy", 409)
	send(a, ticket, "Buy", 200)
	checkBalance(a, 2)
	send(b, ticket, "Refund", 403)
	send(b, ticket, "Gift", 403)
	send(a, ticket, "Gift", 200)
	s.request("POST", "/habits", a, obj{"couple": pair, "revision": rev - 1, "id": ticket, "action": "Coupon", "coupon": obj{"kind": "Refund"}}, 409)
	send(a, ticket, "Use", 403)
	send(a, ticket, "Refund", 409)
	send(b, ticket, "Gift", 409)
	send(a, ticket, "AskRefund", 200)
	send(a, ticket, "ConfirmRefund", 403)
	send(a, ticket, "AskRefund", 409)
	send(b, ticket, "Use", 409)
	checkBalance(a, 2)
	send(b, ticket, "ConfirmRefund", 200)
	send(b, ticket, "ConfirmRefund", 409)
	send(a, ticket, "Buy", 409)
	checkBalance(a, 7)
	checkBalance(b, 0)
	ticket = uuid.NewString()
	send(a, ticket, "Buy", 200)
	send(a, ticket, "Refund", 200)
	send(a, ticket, "Refund", 409)
	checkBalance(a, 7)
	ticket = uuid.NewString()
	send(a, ticket, "Buy", 200)
	send(a, ticket, "Gift", 200)
	send(b, rule, "Close", 200)
	send(b, ticket, "AskRefund", 200)
	send(a, ticket, "Dismiss", 200)
	send(b, ticket, "Use", 200)
	send(b, ticket, "ConfirmUse", 403)
	send(a, ticket, "ConfirmRefund", 409)
	result := send(a, ticket, "ConfirmUse", 200)
	rows := result["coupons"].(map[string]any)["tickets"].([]any)
	if len(rows) != 3 || rows[2].(map[string]any)["state"] != "Used" {
		t.Fatal("missing history")
	}
	send(a, ticket, "ConfirmUse", 409)
	send(a, ticket, "AskRefund", 409)
	send(b, ticket, "Refund", 409)
	checkBalance(a, 2)
	checkBalance(b, 0)
	original := pair
	pair = "other"
	send(a, rule, "Close", 409)
	pair = original
	s.request("POST", "/couple/unbind", a, nil, 200)
	send(a, rule, "Close", 409)
}
