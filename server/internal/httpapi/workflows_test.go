package httpapi

import (
	"com.anki.loomi/server/internal/cache"
	"com.anki.loomi/server/internal/crypto"
	"github.com/google/uuid"
	"strings"
	"testing"
	"time"
)

func TestPairedWorkflows(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.request("POST", "/couple/invite", b, nil, 200)
	s.pair(a, b)
	s.request("POST", "/couple/invite", a, nil, 409)
	s.request("PUT", "/presence", a, obj{"latitude": 23, "longitude": 120, "fuzzy_distance_only": true, "battery_pct": 80}, 200)
	p := s.request("GET", "/presence/partner", b, nil, 200)
	if p["latitude"] != nil || p["longitude"] != nil || p["fuzzy_distance_only"] != true || p["battery_pct"] != float64(80) {
		t.Fatal("privacy")
	}
	future := time.Now().Add(time.Hour).Unix()
	s.request("POST", "/focus/start", a, obj{"title": "read", "ends_at": future}, 200)
	s.request("POST", "/focus/stop", a, nil, 200)
	s.request("POST", "/ldr/nudge", a, nil, 200)
	for path, data := range map[string]obj{
		"/anniversaries": {"title": "day", "calendar_type": "gregorian", "date_str": "2026-12-15", "remind_days": []int{1}},
		"/ldr/daily":     {"title": "Today?"}, "/ldr/capsules": {"title": "future", "content": "hidden", "unlock_at": future},
		"/ldr/footprints": {"title": "test", "latitude": 25, "longitude": 121}, "/ldr/wishes": {"title": "wish"},
		"/ldr/cowatch": {"title": "movie", "url": "https://example.org/movie"},
	} {
		s.request("POST", path, a, data, 200)
		r := s.request("GET", path, b, nil, 200)["rows"].([]any)
		if len(r) != 1 {
			t.Fatal(path)
		}
		if path == "/ldr/daily" {
			qid := r[0].(map[string]any)["id"]
			s.request("POST", path, b, obj{"question_id": qid, "content": "answer"}, 200)
			locked := s.request("GET", path, a, nil, 200)["rows"].([]any)[0].(map[string]any)
			if locked["locked"] != true || locked["content"] != "" {
				t.Fatal("daily question should be locked before a answers")
			}
			s.request("POST", path, a, obj{"question_id": qid, "content": "my answer"}, 200)
			unlocked := s.request("GET", path, a, nil, 200)["rows"].([]any)
			if len(unlocked) != 2 || unlocked[0].(map[string]any)["locked"] != false {
				t.Fatal("daily question should unlock after both answer")
			}
		}
	}
	s.request("PUT", "/profile", a, obj{"nickname": "陈屿", "avatar_url": ""}, 200)
	s.request("PUT", "/couple/meta", a, obj{"love_start_date": "2025-07-05", "next_meeting_date": "2026-12-29", "next_meeting_note": "虹桥接机"}, 200)
	pair := s.request("GET", "/couple", b, nil, 200)
	if pair["partner_nickname"] != "陈屿" || pair["next_meeting_date"] != "2026-12-29" {
		t.Fatal("couple meta/partner nickname")
	}
	post := s.request("POST", "/plaza/posts", a, obj{"title": "hi", "content_md": "hello", "mood": "开心", "weather": "晴"}, 200)
	pid := post["id"].(string)
	pinnedTrue := true
	edited := s.request("PUT", "/plaza/posts/"+pid, a, obj{"title": "hi2", "content_md": "hello2", "pinned": pinnedTrue}, 200)
	if edited["title"] != "hi2" || edited["pinned"] != true {
		t.Fatal("edit/pin post")
	}
	s.request("PUT", "/plaza/space", a, obj{"space_bio": "我们的二人世界"}, 200)
	alb := s.request("POST", "/plaza/albums", a, obj{"name": "旅行", "description": "一起去海边"}, 200)
	albid := alb["id"].(string)
	gb := s.request("POST", "/plaza/guestbook", a, obj{"content": "今天也要想我"}, 200)
	gbid := gb["id"].(string)
	s.request("PUT", "/plaza/guestbook/"+gbid+"/reply", b, obj{"reply_content": "一直想你"}, 200)
	s.request("DELETE", "/plaza/guestbook/"+gbid, a, nil, 200)
	s.request("DELETE", "/plaza/albums/"+albid, a, nil, 200)
	if sniffMedia([]byte{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'}) != "image/heic" {
		t.Fatal("heic sniff")
	}
	r1 := s.request("POST", "/plaza/posts/"+pid+"/reactions", b, obj{"reaction_type": "emoji", "emoji": "❤️"}, 200)
	if r1["deleted"] != nil {
		t.Fatal("first emoji should insert")
	}
	r2 := s.request("POST", "/plaza/posts/"+pid+"/reactions", b, obj{"reaction_type": "emoji", "emoji": "❤️"}, 200)
	if r2["deleted"] != true {
		t.Fatal("second emoji should toggle off")
	}
	s.request("DELETE", "/plaza/posts/"+pid, a, nil, 200)

	acc := s.request("POST", "/finance/accounts", a, obj{"name": "零花钱", "pool_type": "personal", "balance_cents": 1000}, 200)
	aid := acc["id"].(string)
	s.request("PUT", "/finance/accounts/"+aid, a, obj{"name": "新零花钱"}, 200)
	tx := s.request("POST", "/finance/transactions", a, obj{"account_id": aid, "tx_type": "expense", "amount_cents": 200, "category": "餐饮"}, 200)
	s.request("DELETE", "/finance/transactions/"+tx["id"].(string), a, nil, 200)
	accs := s.request("GET", "/finance/accounts", a, nil, 200)["rows"].([]any)
	if accs[0].(map[string]any)["balance_cents"] != float64(1000) {
		t.Fatal("balance rollback after tx delete")
	}
	k, e := uuid.NewV7()
	check(t, e)
	data := obj{"client_msg_id": k.String(), "msg_type": "text", "content_md": "test"}
	m := s.request("POST", "/chat/messages", a, data, 200)
	if m["id"] != s.request("POST", "/chat/messages", a, data, 200)["id"] {
		t.Fatal("duplicate message")
	}
	s.request("POST", "/chat/read", b, obj{"seq": 2}, 200)
	mr1 := s.request("POST", "/chat/messages/"+m["id"].(string)+"/reactions", b, obj{"emoji": "❤️"}, 200)
	if mr1["deleted"] != false {
		t.Fatal("first message reaction should insert")
	}
	mr2 := s.request("POST", "/chat/messages/"+m["id"].(string)+"/reactions", b, obj{"emoji": "❤️"}, 200)
	if mr2["deleted"] != true {
		t.Fatal("second message reaction should toggle off")
	}
	path := "/chat/messages/" + m["id"].(string) + "/recall"
	s.request("POST", path, b, nil, 404)
	s.request("POST", path, a, nil, 200)
	hist := s.request("GET", "/chat/messages?after_seq=0", b, nil, 200)["rows"].([]any)
	if hist[0].(map[string]any)["content_md"] != "[[loomi:nudge]]" {
		t.Fatal("nudge message")
	}
	r := hist[1].(map[string]any)
	if r["read_at"] == nil || r["recalled_at"] == nil || r["content_md"] != "" {
		t.Fatal("read/recall")
	}
	admin := token(s.login("admin"))
	s.request("PUT", "/admin/settings", admin, obj{"turn_host": "turn.example.org", "turn_shared_secret": crypto.Opaque()}, 200)
	ice := s.request("GET", "/webrtc/ice-servers", a, nil, 200)["ice_servers"].([]any)[0].(map[string]any)
	if !strings.Contains(ice["username"].(string), ":") || ice["credential"] == "" {
		t.Fatal("TURN credentials")
	}
}
func TestOwnKickResetAndCodeReuse(t *testing.T) {
	s := setup(t)
	a := s.login("a")
	email := "a@example.org"
	s.request("POST", "/auth/register", "", obj{"email": email, "password": s.pw, "code": s.mail.code, "gender": "male"}, 400)
	tablet := s.request("POST", "/auth/login", "", obj{"email": email, "password": s.pw, "device_id": "tablet"}, 200)
	s.request("DELETE", "/devices/"+tablet["session_id"].(string), token(a), nil, 200)
	s.request("GET", "/devices", token(tablet), nil, 401)
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "reset"}, 429)
	s.api.Cache = new(cache.Cache)
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "reset"}, 200)
	s.request("POST", "/auth/reset-password", "", obj{"email": email, "password": crypto.Opaque(), "code": s.mail.code}, 200)
	s.request("GET", "/devices", token(a), nil, 401)
	s.request("POST", "/auth/login", "", obj{"email": email, "password": s.pw, "device_id": "phone"}, 401)
}
func TestRegistrationDisabled(t *testing.T) {
	s := setup(t)
	s.login("a")
	s.api.Config.RegistrationDisabled = true
	s.request("POST", "/auth/send-code", "", obj{"email": "new@example.org", "purpose": "register"}, 403)
	s.request("POST", "/auth/register", "", obj{"email": "new@example.org", "password": s.pw, "code": "123456"}, 403)
	s.api.Cache = new(cache.Cache)
	s.request("POST", "/auth/send-code", "", obj{"email": "a@example.org", "purpose": "reset"}, 200)
}
