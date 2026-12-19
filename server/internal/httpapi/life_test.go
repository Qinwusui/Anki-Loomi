package httpapi

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"image"
	"image/jpeg"
	"image/png"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
)

// TestLifeAdmin checks that only administrators can read and edit paid-service rules.
func TestLifeAdmin(t *testing.T) {
	s := setup(t)
	const settings = "/admin/life-ai"
	admin, a := token(s.login("admin")), token(s.login("a"))
	s.request("GET", settings, a, nil, 403)
	s.request("PUT", settings, a, obj{"feature": "receipt", "enabled": true, "limit": 5}, 403)
	s.request("PUT", settings, admin, obj{"feature": "receipt", "limit": 1}, 400)
	s.request("PUT", settings, admin, obj{"feature": "receipt", "enabled": true, "limit": 101}, 400)
	if got := s.request("GET", settings, admin, nil, 200); got["enabled"] != false {
		t.Fatal("default access")
	}
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": crypto.Opaque()}, 200)
	s.request("PUT", "/admin/finance-ai", admin, obj{"enabled": true, "paid_confirmed": true}, 200)
	res := s.request("PUT", settings, admin, obj{"feature": "receipt", "enabled": true}, 200)
	if res["enabled"] != true {
		t.Fatal("paid project not applied")
	}
	var receipt bool
	for _, f := range res["features"].([]any) {
		rule := f.(map[string]any)
		if rule["feature"] == "receipt" {
			receipt = rule["limit"] == nil && rule["enabled"] == true && rule["used"] == float64(0)
		}
	}
	if !receipt {
		t.Fatal("missing saved policy")
	}
}

// receiptModel replaces only the network for a confirmed draft in the integration test.
type receiptModel struct{}

// Generate supplies one editable row to the real storage, authorization and entry path.
func (receiptModel) Generate(ctx context.Context, _ life.Feature, _ string, _ []string) (life.Output, error) {
	return life.Output{Title: "午饭", Body: "请核对", Items: []life.Item{{Title: "午饭", Category: "餐饮", Currency: "CNY", Kind: "expense", Date: "2026-05-20", Cents: 1200}}}, ctx.Err()
}

// TestLifeAPI exercises preview, atomic entry confirmation and content-free invalidation.
func TestLifeAPI(t *testing.T) {
	s := setup(t)
	const path = "/life-ai"
	session := s.login("a")
	admin, a, b := token(s.login("admin")), token(session), token(s.login("b"))
	s.pair(a, b)
	s.request("GET", path, "", nil, 401)
	s.request("POST", path, a, obj{"feature": "receipt"}, 400)
	s.request("POST", path, a, obj{"action": "preview", "testing": true}, 400)
	s.request("POST", path+"/entries", a, obj{"id": "bad", "entries": []any{}}, 400)
	s.request("POST", path+"/entries", a, obj{"id": "bad", "entries": []any{obj{"user_id": "b"}}}, 400)
	key := crypto.Opaque()
	s.request("PUT", "/admin/settings", admin, obj{"decision_key": key}, 200)
	s.request("PUT", "/admin/finance-ai", admin, obj{"enabled": true, "paid_confirmed": true}, 200)
	req, err := http.NewRequestWithContext(t.Context(), "GET", s.server.URL+"/api/v1"+path, nil)
	check(t, err)
	req.Header.Set("Authorization", "Bearer "+a)
	resp, err := s.server.Client().Do(req)
	check(t, err)
	check(t, resp.Body.Close())
	if resp.StatusCode != 200 || resp.Header.Get("Cache-Control") != "no-store" {
		t.Fatal("cacheable or inaccessible private state")
	}
	q := obj{"action": "preview", "feature": "receipt", "text": "午饭 12 元"}
	if legacy := s.request("POST", path, a, q, 200); legacy["token"] != nil || !strings.Contains(legacy["message"].(string), "升级") {
		t.Fatal("legacy preview was not blocked")
	}
	p := s.requestWithProtocol("POST", path, a, q, 200, "X-Loomi-AI", "2")
	if p["token"] == nil || !strings.Contains(p["preview"].(string), "午饭 12 元") {
		t.Fatal("preview mismatch")
	}
	old := s.request("POST", path, a, obj{"action": "confirm", "feature": "receipt", "text": "午饭 12 元", "token": p["token"]}, 200)
	if !strings.Contains(old["message"].(string), "升级") {
		t.Fatal("legacy client should not generate")
	}
	uid := session["user"].(map[string]any)["id"].(string)
	db := s.api.Pairs.(lifeStore)
	draft, err := db.Life(t.Context(), uid, store.FinanceAIKeyHash(key), life.Request{Action: "confirm", Feature: life.Receipt, Text: "午饭 12 元", Token: p["token"].(string)}, receiptModel{}, nil)
	check(t, err)
	if len(draft.Drafts) != 1 {
		t.Fatal("missing private draft")
	}
	acct := s.request("POST", "/finance/accounts", a, obj{"name": "个人账户", "pool_type": "personal", "balance_cents": 10000}, 200)
	entries := obj{"id": draft.Drafts[0].ID, "entries": []any{obj{"account_id": acct["id"], "tx_type": "expense", "amount_cents": 1200, "category": "餐饮"}}}
	// A catch-up message confirms subscription before publishing the finance event.
	message, err := uuid.NewV7()
	check(t, err)
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": message.String(), "msg_type": "text", "content_md": "hello"}, 200)
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws?last_seq=0", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	defer func() { check(t, conn.CloseNow()) }()
	var ready ws.Event
	check(t, wsjson.Read(ctx, conn, &ready))
	if ready.Type != "chat.message" {
		t.Fatal("missing catch-up")
	}
	if result := s.request("POST", path+"/entries", a, entries, 200); result["ok"] != true {
		t.Fatal("entry batch not acknowledged")
	}
	var event ws.Event
	check(t, wsjson.Read(ctx, conn, &event))
	if event.Type != "finance.event" || event.Data != nil {
		t.Fatal("missing or unsafe finance invalidation")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("GET", path, b, nil, 403)
}

// TestLifePhoto checks path confinement, aspect ratio, metadata stripping and cancellation.
func TestLifePhoto(t *testing.T) {
	api := new(API)
	api.Config.DataDir = t.TempDir()
	dir := filepath.Join(api.Config.DataDir, "media")
	check(t, os.Mkdir(dir, 0700))
	id := uuid.NewString()
	var buf bytes.Buffer
	check(t, png.Encode(&buf, image.NewGray(image.Rect(0, 0, 2048, 1024))))
	check(t, os.WriteFile(filepath.Join(dir, id), append(buf.Bytes(), []byte("private-data")...), 0600))
	data, err := api.lifePhoto(t.Context(), id)
	check(t, err)
	decoded, err := base64.StdEncoding.DecodeString(data)
	check(t, err)
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(decoded))
	check(t, err)
	if cfg.Width != 1024 || cfg.Height != 512 || bytes.Contains(decoded, []byte("private-data")) || len(decoded) > 1<<20 {
		t.Fatal("invalid thumbnail")
	}
	link := uuid.NewString()
	check(t, os.Symlink(id, filepath.Join(dir, link)))
	bad := uuid.NewString()
	check(t, os.WriteFile(filepath.Join(dir, bad), []byte("invalid content"), 0600))
	for _, name := range []string{"../media/" + id, "", link, bad} {
		if _, err := api.lifePhoto(t.Context(), name); !errors.Is(err, store.Bad) {
			t.Errorf("accepted invalid file %s", name)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := api.lifePhoto(ctx, id); !errors.Is(err, context.Canceled) {
		t.Fatal("lost cancellation")
	}
}

// TestOnDayReadOnly checks the scoped endpoint also works with AI switched off.
func TestOnDayReadOnly(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	day := obj{"date": "2024-02-29", "pair": pair}
	q := obj{"action": "on_day", "feature": "memoir", "on_day": day}
	got := s.request("POST", "/life-ai", a, q, 200)
	if got["token"] != nil || len(got["drafts"].([]any)) != 0 || got["on_day"] == nil {
		t.Fatal("expected scoped browse only")
	}
	day["date"] = "2025-02-29"
	s.request("POST", "/life-ai", a, q, 400)
	day["date"] = "2024-02-29"
	day["pair"] = "other"
	s.request("POST", "/life-ai", a, q, 403)
}
