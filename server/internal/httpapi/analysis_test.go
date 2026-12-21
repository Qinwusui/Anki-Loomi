package httpapi

import (
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/crypto"
)

// TestAnalysisPreview exercises the actual authenticated API without contacting Gemini.
func TestAnalysisPreview(t *testing.T) {
	s := setup(t)
	const path = "/finance/analysis"
	admin := token(s.login("admin"))
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	s.request("GET", path, "", nil, 401)
	if got := s.request("GET", path, a, nil, 200); got["enabled"] != false || got["mine_available"] != nil || got["shared_available"] != nil || got["reset_at"] != nil {
		t.Fatal("default state")
	}
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": crypto.Opaque()}, 200)
	s.request("PUT", "/admin/finance-ai", admin, obj{"enabled": true, "paid_confirmed": true}, 200)
	account := s.request("POST", "/finance/accounts", a, obj{"name": "private-name", "pool_type": "personal", "balance_cents": 10000}, 200)
	s.request("POST", "/finance/transactions", a, obj{"account_id": account["id"], "tx_type": "expense", "amount_cents": 132, "category": "餐饮", "note": "private-note"}, 200)
	q := obj{"action": "preview", "accounts": []any{account["id"]}, "month": time.Now().In(analysis.Beijing).Format("2006-01"), "details": true}
	s.requestWithProtocol("POST", path, b, q, 403, "X-Loomi-AI", "2")
	if legacy := s.request("POST", path, a, q, 200); legacy["token"] != nil || !strings.Contains(legacy["message"].(string), "升级") {
		t.Fatal("legacy preview was not blocked")
	}
	view := s.requestWithProtocol("POST", path, a, q, 200, "X-Loomi-AI", "2")
	if text, ok := view["preview"].(string); !ok || strings.Contains(text, "private-") || !strings.Contains(text, "1.32") || view["token"] == nil || view["request_id"] == nil || strings.Contains(text, "额度") {
		t.Fatal("preview fields")
	}
	old := s.request("POST", path, a, obj{"action": "confirm", "token": view["token"]}, 200)
	if !strings.Contains(old["message"].(string), "升级") {
		t.Fatal("legacy client should not generate")
	}
	q["action"] = "private_preview"
	s.request("POST", path, a, q, 400)
	private := s.requestWithProtocol("POST", path, a, q, 200, "X-Loomi-AI", "2")
	if private["private_preview"] != true || private["token"] == nil || strings.Contains(private["preview"].(string), "自动发送") {
		t.Fatal("private review unavailable")
	}
	q["action"] = "preview"
	q["testing"] = true
	s.request("POST", path, a, q, 400)
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("GET", path, b, nil, 403)
}
