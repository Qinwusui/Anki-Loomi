package httpapi

import (
	"github.com/google/uuid"
	"strings"
	"testing"
	"time"
)

const privatePath = "/chat/bot/private"

// A preview cannot publish even on the legacy endpoint. Only the owner can share
// the exact answer, and a retry after a lost response creates no second message.
func TestPrivateCommands(t *testing.T) {
	s, a, b, cid := botFixture(t)
	cash := s.request("POST", "/finance/accounts", a, obj{"pool_type": "personal", "name": "随身"}, 200)["id"]
	partner := s.request("POST", "/finance/accounts", b, obj{"pool_type": "personal", "name": "伴侣"}, 200)["id"]
	stamp := time.Now().Unix() - 3600
	entry := func(amount, offset int64, note string) obj {
		return obj{"type": "expense", "category": "其他", "account_id": cash, "amount_cents": amount, "occurred_at": stamp + offset, "note": note}
	}
	stage := botWrite(cid, "stage", obj{"kind": "ledger", "entries": []obj{entry(1234, 0, "茶%馆"), entry(888, 1, "茶%馆"), entry(999, 0, "茶水馆")}})
	s.request("POST", botPath, a, stage, 400)
	s.request("POST", privatePath, a, botAsk(cid, "/问 余额"), 400)
	draft := s.request("POST", privatePath, a, stage, 200)["draft"]
	if len(botHistory(s, b)) != 0 {
		t.Fatal("posted preview")
	}
	s.request("POST", privatePath, b, botWrite(cid, "confirm", draft), 409)
	confirm := botWrite(cid, "confirm", draft)
	for range 2 {
		s.request("POST", privatePath, a, confirm, 200)
	}
	rows := s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any)
	if len(rows) != 3 {
		t.Fatal("duplicated batch")
	}
	forged := entry(100, 0, "forged")
	forged["account_id"] = partner
	s.request("POST", privatePath, a, botWrite(cid, "stage", obj{"kind": "ledger", "entries": []obj{forged}}), 403)
	read := obj{"id": uuid.NewString(), "action": "read", "couple": cid, "filter": obj{"start": stamp, "end": stamp + 1, "merchant": "茶%馆", "scope": "mine"}}
	out := s.request("POST", privatePath, a, read, 200)
	answer, _ := out["answer"].(string)
	if !strings.Contains(answer, "12.34") || strings.Contains(answer, "伴侣") || len(botHistory(s, b)) != 0 {
		t.Fatal("merchant, scope, range or privacy")
	}
	share := obj{"id": uuid.NewString(), "action": "share", "couple": cid, "source": read["id"]}
	s.request("POST", privatePath, b, share, 409)
	for range 2 {
		s.request("POST", privatePath, a, share, 200)
	}
	if messages := botHistory(s, b); len(messages) != 1 || !strings.Contains(messages[0].(map[string]any)["content_md"].(string), "12.34") {
		t.Fatal("expected one explicit result")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("POST", privatePath, a, read, 403)
}

// Only a confirmed round posts an invitation. Changing the earlier selection
// requires a fresh version and explicit replacement. Read never calls Ask.
func TestPrivateDecisionAndRead(t *testing.T) {
	s, a, b, cid := botFixture(t)
	s.request("PUT", "/couple/meta", a, obj{"love_start_date": "2025-01-01"}, 200)
	read := botAsk(cid, "/在一起多久")
	read["action"] = "read"
	if result := s.request("POST", privatePath, a, read, 200); !strings.Contains(result["answer"].(string), "在一起") {
		t.Fatal("missing duration")
	}
	start := func(name string) any {
		return s.request("POST", privatePath, a, botWrite(cid, "stage", obj{"kind": "decision", "title": name, "options": []string{"慢跑", "散步"}}), 200)["draft"]
	}
	first := start("活动")
	if len(botHistory(s, b)) != 0 {
		t.Fatal("exposed preview or question")
	}
	s.request("POST", privatePath, a, botWrite(cid, "confirm", first), 200)
	next := start("换个活动")
	check := s.request("POST", privatePath, a, botWrite(cid, "confirm", next), 200)
	if check["status"] != "replace" || len(botHistory(s, b)) != 1 {
		t.Fatal("skipped replace")
	}
	latest := check["draft"].(map[string]any)
	latest["replace"] = true
	s.request("POST", privatePath, a, botWrite(cid, "confirm", latest), 200)
	messages := botHistory(s, b)
	if len(messages) != 2 || strings.Contains(messages[1].(map[string]any)["content_md"].(string), "慢跑") {
		t.Fatal("unexpected invitation contents")
	}
}
