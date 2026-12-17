package httpapi

import (
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"github.com/google/uuid"
)

const botPath = "/chat/bot"

func botFixture(t *testing.T) (*suite, string, string, string) {
	t.Helper()
	s := setup(t)
	a, b := token(s.login("alice")), token(s.login("bob"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	return s, a, b, cid
}

func botAsk(cid, text string) obj {
	return obj{"id": uuid.NewString(), "couple": cid, "action": "ask", "bot": "yu", "text": text}
}

func botWrite(cid, action string, d any) obj {
	return obj{"id": uuid.NewString(), "couple": cid, "action": action, "draft": d}
}

func botHistory(s *suite, who string) []any {
	return s.request("GET", "/chat/messages?after_seq=0", who, nil, 200)["rows"].([]any)
}

// Both users see the authored question. A personal receipt and all corrections
// remain absent from the shared history even after the owner confirms the ledger.
func TestBotPrivateWorkflow(t *testing.T) {
	s, a, b, cid := botFixture(t)
	ask := botAsk(cid, "/记账 午饭15.30元")
	s.request("POST", botPath, a, ask, 422)
	s.request("POST", "/finance/accounts", a, obj{"pool_type": "personal", "name": "餐费"}, 200)
	out := s.request("POST", botPath, a, ask, 200)
	if out["bot"] != "zhang" || out["status"] != "draft" {
		t.Fatal("routing")
	}
	draft := out["draft"].(map[string]any)
	if first := draft["entries"].([]any)[0].(map[string]any); first["amount_cents"] != float64(1530) {
		t.Fatal("unexpected amount")
	}
	s.request("POST", botPath, a, ask, 200)
	if len(botHistory(s, b)) != 1 {
		t.Fatal("expected a single authored question")
	}
	if v := s.request("GET", botPath+"?couple="+cid, b, nil, 200); v["draft"] != nil || v["accounts"] != nil {
		t.Fatal("leaked draft or write permission")
	}
	if v := s.request("GET", botPath+"?couple="+cid, a, nil, 200); v["draft"] == nil {
		t.Fatal("missing owner recovery")
	}
	s.request("POST", botPath, b, botWrite(cid, "confirm", draft), 409)
	rewrite := botWrite(cid, "rewrite", draft)
	rewrite["text"] = "改成18元"
	newDraft := s.request("POST", botPath, a, rewrite, 200)["draft"].(map[string]any)
	s.request("POST", botPath, a, botWrite(cid, "confirm", draft), 409)
	confirm := botWrite(cid, "confirm", newDraft)
	for range 2 {
		if v := s.request("POST", botPath, a, confirm, 200); v["status"] != "success" || v["draft"] == nil {
			t.Fatal("expected success")
		}
	}
	s.request("POST", botPath, a, botWrite(cid, "confirm", newDraft), 409)
	txs := s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any)
	if len(txs) != 1 || txs[0].(map[string]any)["amount_cents"] != float64(1800) {
		t.Fatal("unexpected ledger mutation")
	}
	// Changing only the amount must keep the merchant and original timestamp through confirmation.
	entry := draft["entries"].([]any)[0].(map[string]any)
	tx := txs[0].(map[string]any)
	if tx["note"] != "午饭" || tx["occurred_at"] != entry["occurred_at"] {
		t.Fatal("ledger lost the original description or time")
	}
	if len(botHistory(s, b)) != 1 {
		t.Fatal("private detail in chat")
	}
	ask = botAsk(cid, "/记账 取消 12元")
	cancelDraft := s.request("POST", botPath, a, ask, 200)["draft"]
	s.request("POST", botPath, a, botWrite(cid, "cancel", cancelDraft), 200)
	s.request("POST", botPath, a, ask, 409)
	s.request("POST", botPath, a, botWrite(cid, "confirm", cancelDraft), 409)
	if v := s.request("GET", botPath+"?couple="+cid, a, nil, 200); v["draft"] != nil {
		t.Fatal("revived canceled proposal")
	}
}

// An answer is based only on this pair's deterministic dates. Batch writes
// reject a forged account atomically, even when the first entry was valid.
func TestBotQuestionsAndSharedLedger(t *testing.T) {
	s, a, b, cid := botFixture(t)
	s.request("PUT", "/couple/meta", a, obj{"love_start_date": time.Now().In(analysis.Beijing).Format(time.DateOnly)}, 200)
	ask := botAsk(cid, "@小账 我们在一起多久了")
	ask["bot"] = "zhang"
	for range 2 {
		if got := s.request("POST", botPath, a, ask, 200); got["status"] != "answered" || got["bot"] != "yu" {
			t.Fatal("incorrect handoff")
		}
	}
	rows := botHistory(s, b)
	if len(rows) != 2 || !strings.Contains(rows[1].(map[string]any)["bot_card"].(string), "第 1 天") {
		t.Fatal("wrong day or duplicate answer")
	}
	ask["text"] = "变更请求"
	s.request("POST", botPath, a, ask, 409)
	s.request("POST", "/finance/accounts", a, obj{"pool_type": "shared", "name": "日常"}, 200)
	d := s.request("POST", botPath, a, botAsk(cid, "/记账 共同晚餐 20元"), 200)["draft"].(map[string]any)
	entries := d["entries"].([]any)
	d["entries"] = append(entries, obj{"account_id": "forged", "type": "income", "amount_cents": 100, "category": "示例", "occurred_at": time.Now().Unix()})
	s.request("POST", botPath, a, botWrite(cid, "confirm", d), 403)
	if v := s.request("GET", "/finance/transactions", a, nil, 200)["rows"]; v != nil && len(v.([]any)) > 0 {
		t.Fatal("partially committed batch")
	}
	d["entries"] = entries
	s.request("POST", botPath, a, botWrite(cid, "confirm", d), 200)
	rows = botHistory(s, b)
	if len(rows) != 4 || !strings.Contains(rows[3].(map[string]any)["bot_card"].(string), "transaction") {
		t.Fatal("missing transaction reference")
	}
	s.request("POST", botPath, a, botAsk(cid, "/问 共同账本今天花了多少"), 200)
	rows = botHistory(s, b)
	if !strings.Contains(rows[len(rows)-1].(map[string]any)["bot_card"].(string), "20.00") {
		t.Fatal("wrong monetary answer")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("GET", botPath+"?couple="+cid, a, nil, 403)
	s.request("POST", botPath, b, botAsk(cid, "/问 账单"), 403)
}

// A stand-alone replace flag cannot supersede a round. A fresh vote invalidates
// an earlier replacement check. Retrying a successful confirmation is idempotent.
func TestBotDecisionReplacement(t *testing.T) {
	s, a, b, cid := botFixture(t)
	initial := s.request("POST", "/decisions", a, obj{"action": "create", "couple": cid, "title": "晚餐", "options": []string{"甲", "乙"}}, 200)["current"].(map[string]any)
	draft := s.request("POST", botPath, a, botAsk(cid, "/决定 周末：踏青、看展"), 200)["draft"].(map[string]any)
	for i := 0; i < 2; i++ {
		draft["replace"] = true
		out := s.request("POST", botPath, a, botWrite(cid, "confirm", draft), 200)
		if out["status"] != "replace" {
			t.Fatal("missing replacement confirmation")
		}
		draft = out["draft"].(map[string]any)
		if i == 0 {
			s.request("POST", "/decisions", b, obj{"action": "submit", "couple": cid, "id": initial["id"], "version": 1, "vote": obj{"ratings": []int{3, 1}}}, 200)
		}
	}
	draft["replace"] = true
	confirm := botWrite(cid, "confirm", draft)
	for range 2 {
		s.request("POST", botPath, a, confirm, 200)
	}
	r := s.request("GET", "/decisions?couple="+cid, b, nil, 200)["current"].(map[string]any)
	if r["title"] != "周末" || r["invite"] == "" || len(botHistory(s, b)) != 3 {
		t.Fatal("invitation was not atomically created once")
	}
}

// TestBotIncompleteLedger checks that an ambiguous batch needs explicit repair and commits just once.
func TestBotIncompleteLedger(t *testing.T) {
	s, a, _, cid := botFixture(t)
	account := s.request("POST", "/finance/accounts", a, obj{"pool_type": "personal", "name": "现金"}, 200)
	result := s.request("POST", botPath, a, botAsk(cid, "/记账 共同早餐和午餐 12、34元"), 200)
	draft := result["draft"].(map[string]any)
	rows := draft["entries"].([]any)
	if len(rows) != 2 {
		t.Fatal("expected both placeholders")
	}
	s.request("POST", botPath, a, botWrite(cid, "confirm", draft), 400)
	for i, row := range rows {
		entry := row.(map[string]any)
		if entry["account_id"] != "" || entry["amount_cents"] != float64(0) {
			t.Fatal("unexpected default")
		}
		entry["amount_cents"] = []int{1200, 3400}[i]
	}
	s.request("POST", botPath, a, botWrite(cid, "confirm", draft), 403)
	for _, row := range rows {
		row.(map[string]any)["account_id"] = account["id"]
	}
	confirm := botWrite(cid, "confirm", draft)
	for range 2 {
		s.request("POST", botPath, a, confirm, 200)
	}
	txs := s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any)
	if len(txs) != 2 {
		t.Fatal("repair or retry produced wrong entry count")
	}
}
