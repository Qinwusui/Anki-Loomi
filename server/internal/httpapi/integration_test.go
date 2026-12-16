package httpapi

import (
	"bytes"
	"com.anki.loomi/server/internal/cache"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/mailer"
	"com.anki.loomi/server/internal/store/sqlite"
	"com.anki.loomi/server/internal/ws"
	"context"
	"encoding/json"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type obj map[string]any
type mailbox struct{ code string }

func (m *mailbox) Send(ctx context.Context, to, code string) error { m.code = code; return ctx.Err() }

type suite struct {
	t      *testing.T
	db     *sqlite.DB
	api    *API
	server *httptest.Server
	mail   *mailbox
	pw     string
}

func check(t *testing.T, e error) {
	t.Helper()
	if e != nil {
		t.Fatal(e)
	}
}
func setup(t *testing.T) *suite {
	cfg := config.Config{DataDir: t.TempDir(), Master: []byte(crypto.Opaque()[:32]), JWT: []byte(crypto.Opaque()), Defaults: config.Settings{Weather: "open-meteo", TURNPort: 3478, TLS: 5349, SMTPPort: 587}}
	check(t, os.Mkdir(filepath.Join(cfg.DataDir, "media"), 0700))
	d, e := sqlite.Open(t.Context(), filepath.Join(cfg.DataDir, "loomi.db"), cfg)
	check(t, e)
	s := &suite{t: t, db: d, mail: &mailbox{}, pw: crypto.Opaque()}
	check(t, d.Seed(t.Context(), "admin@example.org", s.pw))
	h := ws.New(d, d)
	s.api = &API{Config: cfg, Auth: d, Profiles: d, Cycles: d, Pairs: d, Settings: d, Hub: h, Mail: s.mail, Cache: &cache.Cache{}}
	s.server = httptest.NewServer(s.api.Router())
	t.Cleanup(func() { h.Close(); s.server.Close(); check(t, d.Close()) })
	return s
}
func (s *suite) request(method, path, token string, data any, status int) obj {
	s.t.Helper()
	return s.requestVersion(method, path, token, data, status, "")
}

func (s *suite) requestVersion(method, path, token string, data any, status int, locationVersion string) obj {
	s.t.Helper()
	return s.requestWithProtocol(method, path, token, data, status, "X-Loomi-Location", locationVersion)
}

// requestWithProtocol allows each API to negotiate its own compatibility header.
func (s *suite) requestWithProtocol(method, path, token string, data any, status int, header, version string) obj {
	s.t.Helper()
	var b bytes.Buffer
	mime := "application/json"
	if file, ok := data.([]byte); ok {
		w := multipart.NewWriter(&b)
		p, e := w.CreateFormFile("file", "a.png")
		check(s.t, e)
		_, e = p.Write(file)
		check(s.t, e)
		check(s.t, w.Close())
		mime = w.FormDataContentType()
	} else if data != nil {
		check(s.t, json.NewEncoder(&b).Encode(data))
	}
	r, e := http.NewRequestWithContext(s.t.Context(), method, s.server.URL+"/api/v1"+path, &b)
	check(s.t, e)
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	r.Header.Set("Content-Type", mime)
	if version != "" {
		r.Header.Set(header, version)
	}
	resp, e := s.server.Client().Do(r)
	check(s.t, e)
	defer resp.Body.Close()
	if resp.StatusCode != status {
		s.t.Fatalf("%s %s got %d want %d", method, strings.Split(path, "?")[0], resp.StatusCode, status)
	}
	if !strings.Contains(resp.Header.Get("Content-Type"), "json") {
		raw, e := io.ReadAll(resp.Body)
		check(s.t, e)
		return obj{"raw": raw}
	}
	var out any
	check(s.t, json.NewDecoder(resp.Body).Decode(&out))
	if m, ok := out.(map[string]any); ok {
		return m
	}
	return obj{"rows": out}
}
func (s *suite) login(name string) obj {
	email := name + "@example.org"
	if name != "admin" {
		s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
		s.request("POST", "/auth/register", "", obj{"email": email, "code": s.mail.code, "password": s.pw, "gender": "male"}, 200)
	}
	return s.request("POST", "/auth/login", "", obj{"email": email, "password": s.pw, "device_id": "phone"}, 200)
}
func token(o obj) string { return o["access_token"].(string) }
func (s *suite) pair(a, b string) {
	p := s.request("POST", "/couple/invite", a, nil, 200)
	s.request("POST", "/couple/join", b, obj{"invite_code": p["invite_code"]}, 200)
}
func TestDeviceRotationAndReplay(t *testing.T) {
	s := setup(t)
	a := s.login("a")
	b := s.login("b")
	s.request("GET", "/devices", "", nil, 401)
	s.request("GET", "/admin/devices", token(a), nil, 403)
	s.request("DELETE", "/devices/"+a["session_id"].(string), token(b), nil, 404)
	refresh := func(dev string, status int) obj {
		return s.request("POST", "/auth/refresh", "", obj{"device_id": dev, "refresh_token": a["refresh_token"]}, status)
	}
	refresh("wrong", 401)
	r := refresh("phone", 200)
	if a["refresh_token"] == r["refresh_token"] {
		t.Fatal("not rotated")
	}
	s.request("GET", "/devices", token(r), nil, 200)
	refresh("phone", 401)
	s.request("GET", "/devices", token(r), nil, 401)
	s.request("POST", "/auth/refresh", "", obj{"device_id": "phone", "refresh_token": r["refresh_token"]}, 401)
	s.request("GET", "/devices", token(b), nil, 200)
}
func TestSettingsAndEmbeddedConsole(t *testing.T) {
	s := setup(t)
	admin := token(s.login("admin"))
	s.api.Mail = mailer.Sender{Settings: s.db}
	s.request("POST", "/auth/send-code", "", obj{"purpose": "register", "email": "new@example.org"}, 503)
	secret := crypto.Opaque()
	out := s.request("PUT", "/admin/settings", admin, obj{"turn_host": "turn.example.org", "turn_shared_secret": secret, "map_provider": "demo"}, 200)
	if out["turn_shared_secret"] != nil {
		t.Fatal("secret disclosed")
	}
	s.request("PUT", "/admin/settings", admin, obj{"turn_port": 3480}, 200)
	cfg, e := s.db.Load(t.Context())
	check(t, e)
	if cfg.Secret != secret || cfg.TURNPort != 3480 {
		t.Fatal("settings lost")
	}
	for _, path := range []string{"/", "/console.js", "/console.css", "/health"} {
		resp, e := s.server.Client().Get(s.server.URL + path)
		check(t, e)
		body, e := io.ReadAll(resp.Body)
		resp.Body.Close()
		check(t, e)
		if resp.StatusCode != 200 || len(body) == 0 || path == "/" && !bytes.Contains(body, []byte("恋屿 / Loomi")) {
			t.Fatal(path)
		}
	}
}
func TestMediaAndCoupleBoundaries(t *testing.T) {
	s := setup(t)
	a, b, c, d := token(s.login("a")), token(s.login("b")), token(s.login("c")), token(s.login("d"))
	s.pair(a, b)
	s.pair(c, d)
	file := []byte("\x89PNG\r\n\x1a\nhello")
	m := s.request("POST", "/media/upload", a, file, 200)
	sign := "/media/sign/" + m["id"].(string)
	x := s.request("GET", sign, b, nil, 200)
	path := strings.TrimPrefix(x["url"].(string), "/api/v1")
	if !bytes.Equal(s.request("GET", path, b, nil, 200)["raw"].([]byte), file) {
		t.Fatal("content mismatch")
	}
	s.request("GET", path+"x", a, nil, 403)
	s.request("GET", sign, c, nil, 404)
	s.request("GET", path, c, nil, 404)
	p := s.request("POST", "/plaza/posts", a, obj{"title": "couple"}, 200)
	s.request("GET", "/plaza/posts/"+p["id"].(string)+"/reactions", d, nil, 404)
	s.request("POST", "/couple/unbind", a, nil, 200)
	s.request("POST", "/media/upload", b, file, 409)
	s.request("GET", path, b, nil, 200)
	s.request("POST", "/finance/accounts", a, obj{"name": "x", "pool_type": "personal"}, 409)
	s.request("POST", "/couple/unbind/cancel", b, nil, 200)
	s.request("POST", "/finance/accounts", a, obj{"name": "x", "pool_type": "shared"}, 200)
}
func TestWebSocketCatchupAckSignalAndKick(t *testing.T) {
	s := setup(t)
	a, b, admin := s.login("a"), s.login("b"), s.login("admin")
	s.pair(token(a), token(b))
	msg := func() obj {
		k, e := uuid.NewV7()
		check(t, e)
		return obj{"client_msg_id": k.String(), "msg_type": "text", "content_md": "hello"}
	}
	for range 2 {
		s.request("POST", "/chat/messages", token(a), msg(), 200)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	dial := func(o obj) *websocket.Conn {
		c, _, e := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws?last_seq=1", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + token(o)}}})
		check(t, e)
		t.Cleanup(func() { c.CloseNow() })
		return c
	}
	read := func(c *websocket.Conn, want string) ws.Event {
		t.Helper()
		var ev ws.Event
		check(t, wsjson.Read(ctx, c, &ev))
		if ev.Type != want {
			t.Fatalf("got %s want %s", ev.Type, want)
		}
		return ev
	}
	ca, cb := dial(a), dial(b)
	for _, c := range []*websocket.Conn{ca, cb} {
		if read(c, "chat.message").Data.(map[string]any)["seq"] != float64(2) {
			t.Fatal("last_seq")
		}
	}
	check(t, wsjson.Write(ctx, ca, obj{"type": "chat.message", "data": msg()}))
	read(ca, "chat.message")
	read(ca, "chat.ack")
	read(cb, "chat.message")
	check(t, wsjson.Write(ctx, ca, obj{"type": "webrtc.signal", "data": obj{"kind": "offer"}}))
	read(cb, "webrtc.signal")
	s.request("POST", "/couple/unbind", token(a), nil, 200)
	if ev := read(cb, "cycle.changed"); ev.Data != nil || ev.User != "" || ev.Couple != "" {
		t.Fatal("unexpected unbind details")
	}
	for range 2 {
		if read(cb, "presence.status").Data.(map[string]any)["location_mode"] != nil {
			t.Fatal("legacy socket received sharing mode")
		}
	}
	check(t, wsjson.Write(ctx, cb, obj{"type": "watch.sync"}))
	if read(cb, "error").Data != "cooling_off" {
		t.Fatal("mutation allowed")
	}
	s.request("DELETE", "/admin/devices/"+b["session_id"].(string), token(admin), nil, 200)
	read(cb, "session.kick")
	s.request("GET", "/devices", token(b), nil, 401)
}
