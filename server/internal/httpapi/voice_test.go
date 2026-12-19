package httpapi

import (
	"context"
	"errors"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestVoiceRenewal uses a real authenticated connection and the legacy socket's close as the expiry barrier.
func TestVoiceRenewal(t *testing.T) {
	s := setup(t)
	a, b := s.login("a"), s.login("b")
	s.pair(token(a), token(b))
	pair := s.request("GET", "/couple", token(a), nil, 200)["id"].(string)
	other := s.request("POST", "/auth/login", "", obj{"email": "a@example.org", "password": s.pw, "device_id": "tablet"}, 200)
	original, e := crypto.Parse(s.api.Config.JWT, token(a), time.Now())
	check(t, e)
	short, e := crypto.Access(s.api.Config.JWT, original.Subject, original.Session, original.Device, time.Now().Add(3*time.Second-crypto.AccessTTL))
	check(t, e)
	ctx, cancel := context.WithTimeout(t.Context(), 9*time.Second)
	defer cancel()
	dial := func(negotiate bool) (*websocket.Conn, string) {
		header := http.Header{"Authorization": {"Bearer " + short}, "X-Loomi-Pat": {"1"}}
		if negotiate {
			header.Set("X-Loomi-Voice", "1")
		}
		c, res, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: header})
		check(t, err)
		t.Cleanup(func() {
			if err := c.CloseNow(); err != nil && !errors.Is(err, net.ErrClosed) {
				t.Error(err)
			}
		})
		var ev ws.Event
		check(t, wsjson.Write(ctx, c, obj{"type": "ping"}))
		check(t, wsjson.Read(ctx, c, &ev))
		if ev.Type != "pong" {
			t.Fatal("not ready")
		}
		return c, res.Header.Get("X-Loomi-Voice")
	}
	old, empty := dial(false)
	live, id := dial(true)
	sibling, second := dial(true)
	if empty != "" || id == "" || id == second {
		t.Fatal("negotiation must be private to one connection")
	}
	renew := func(bearer, owner, connection string, status int) {
		t.Helper()
		s.request("POST", "/ws/voice", bearer, obj{"couple": owner, "connection": connection}, status)
	}
	renew("", pair, id, 401)
	renew(token(b), pair, id, 403)
	renew(token(other), pair, id, 403)
	renew(token(a), "stale", id, 403)
	fresh := s.request("POST", "/auth/refresh", "", obj{"refresh_token": a["refresh_token"], "device_id": "phone"}, 200)
	renew(token(fresh), pair, id, 200)
	for _, socket := range []*websocket.Conn{old, sibling} {
		if _, _, err := socket.Read(ctx); err == nil || ctx.Err() != nil {
			t.Fatal("unrenewed socket survived original deadline")
		}
	}
	_, err := crypto.Parse(s.api.Config.JWT, short, time.Now())
	if err == nil {
		t.Fatal("did not cross original expiry")
	}
	renew(token(fresh), pair, second, 403)
	renew(short, pair, id, 401)
	check(t, wsjson.Write(ctx, live, obj{"type": "webrtc.signal", "data": obj{"sleep": "Pulse"}}))
	var event ws.Event
	check(t, wsjson.Read(ctx, live, &event))
	if event.Type != "webrtc.signal" || event.Couple != pair || s.api.Hub.PatTargets(original.Subject) == nil {
		t.Fatal("renewal lost call or pat")
	}
	s.request("POST", "/couple/unbind", token(fresh), nil, 200)
	renew(token(fresh), pair, id, 409)
	if _, _, err := live.Read(ctx); err == nil || ctx.Err() != nil {
		t.Fatal("voice connection survived unbind")
	}
	s.request("POST", "/couple/unbind/cancel", token(b), nil, 200)
	renew(token(fresh), pair, id, 403)
	s.request("DELETE", "/devices/"+original.Session, token(fresh), nil, 200)
	renew(token(fresh), pair, id, 401)
}
