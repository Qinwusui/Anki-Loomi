package httpapi

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/cache"
	"com.anki.loomi/server/internal/crypto"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestGenderLifecycle covers registration validation without consuming the
// email code, all profile projections, reset, and legacy one-time completion.
func TestGenderLifecycle(t *testing.T) {
	s := setup(t)
	email := "new@example.org"
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
	input := obj{"email": email, "code": s.mail.code, "password": s.pw}
	s.request("POST", "/auth/register", "", input, 400)
	for _, v := range []any{nil, "", "other", "FEMALE", " male ", true} {
		input["gender"] = v
		s.request("POST", "/auth/register", "", input, 400)
	}
	input["gender"] = "female"
	s.request("POST", "/auth/register", "", input, 200)
	login := func(password string) obj {
		return s.request("POST", "/auth/login", "", obj{"email": email, "device_id": "phone", "password": password}, 200)
	}
	assertGender := func(user map[string]any, want string) {
		t.Helper()
		if user["gender"] != want {
			t.Fatal("gender projection mismatch")
		}
	}
	session := login(s.pw)
	assertGender(session["user"].(map[string]any), "female")
	rotated := s.request("POST", "/auth/refresh", "", obj{"device_id": "phone", "refresh_token": session["refresh_token"]}, 200)
	assertGender(rotated["user"].(map[string]any), "female")
	a := token(rotated)
	assertGender(s.request("GET", "/profile", a, nil, 200), "female")
	assertGender(s.request("PUT", "/profile", a, obj{"nickname": "profile"}, 200), "female")
	s.request("PUT", "/profile", a, obj{"nickname": "profile", "gender": "male"}, 400)
	s.request("PUT", "/profile/gender", a, obj{"gender": "male"}, 409)
	s.api.Cache = new(cache.Cache)
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "reset"}, 200)
	password := crypto.Opaque()
	s.request("POST", "/auth/reset-password", "", obj{"email": email, "password": password, "code": s.mail.code, "gender": "male"}, 200)
	assertGender(login(password)["user"].(map[string]any), "female")

	legacy := s.login("admin")
	assertGender(legacy["user"].(map[string]any), "")
	a = token(legacy)
	assertGender(s.request("GET", "/profile", a, nil, 200), "")
	s.request("GET", "/devices", a, nil, 200)
	s.request("GET", "/cycle", a, nil, 403)
	s.request("PUT", "/profile/gender", a, obj{}, 400)
	s.request("PUT", "/profile/gender", a, obj{"gender": "other"}, 400)
	for range 2 {
		assertGender(s.request("PUT", "/profile/gender", a, obj{"gender": "male"}, 200), "male")
	}
	s.request("PUT", "/profile/gender", a, obj{"gender": "female"}, 409)
	assertGender(s.request("GET", "/profile", a, nil, 200), "male")
}

// TestLegacyCycleViewer verifies that even an explicit grant cannot bypass
// profile completion. The existing session becomes eligible immediately.
func TestLegacyCycleViewer(t *testing.T) {
	s := setup(t)
	email := "owner@example.org"
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
	owner := s.request("POST", "/auth/register", "", obj{"email": email, "code": s.mail.code, "password": s.pw, "gender": "female"}, 200)["user_id"]
	a := token(s.request("POST", "/auth/login", "", obj{"email": email, "device_id": "phone", "password": s.pw}, 200))
	legacy := token(s.login("admin"))
	s.pair(a, legacy)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	s.request("PUT", "/cycle", a, obj{"owner_id": owner, "revision": 0, "paused": false, "periods": []obj{{"start": "2000-01-01"}}, "days": []obj{}}, 200)
	s.request("PUT", "/cycle/share", a, obj{"owner_id": owner, "revision": 1, "couple_id": cid, "enabled": true}, 200)
	hidden := s.request("GET", "/cycle/partner", legacy, nil, 200)
	if hidden["authorized"] != false || hidden["prediction_allowed"] != false || len(hidden["periods"].([]any)) != 0 {
		t.Fatal("legacy viewer bypassed profile completion")
	}
	s.request("PUT", "/profile/gender", legacy, obj{"gender": "female"}, 200)
	shared := s.request("GET", "/cycle/partner", legacy, nil, 200)
	if shared["authorized"] != true || len(shared["periods"].([]any)) != 1 {
		t.Fatal("completed viewer unable to read shared dates")
	}
}

// TestCycleHTTP exercises the whole projection contract and checks socket
// privacy with ordered ping barriers instead of timing assumptions.
func TestCycleHTTP(t *testing.T) {
	s := setup(t)
	email := "owner@example.org"
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
	owner := s.request("POST", "/auth/register", "", obj{"email": email, "code": s.mail.code, "password": s.pw, "gender": "female"}, 200)["user_id"]
	a := token(s.request("POST", "/auth/login", "", obj{"email": email, "device_id": "phone", "password": s.pw}, 200))
	partner := s.login("b")
	b := token(partner)
	otherID := partner["user"].(map[string]any)["id"]
	c := token(s.login("admin"))
	s.request("GET", "/cycle", "", nil, 401)
	s.request("GET", "/cycle/partner", "", nil, 401)
	s.request("PUT", "/cycle", "", nil, 401)
	s.request("PUT", "/cycle/share", "", nil, 401)
	s.request("GET", "/cycle", b, nil, 403)
	s.request("GET", "/admin/cycle", c, nil, 404)
	empty := s.request("GET", "/cycle", a, nil, 200)
	if empty["sharing"] != false || empty["revision"] != float64(0) || len(empty["periods"].([]any)) != 0 || len(empty["days"].([]any)) != 0 {
		t.Fatal("unexpected owner default")
	}
	assertPrivate := func(tok string) {
		t.Helper()
		v := s.request("GET", "/cycle/partner", tok, nil, 200)
		if len(v) != 3 || v["authorized"] != false || v["prediction_allowed"] != false || len(v["periods"].([]any)) != 0 {
			t.Fatal("unavailable projection leaked data")
		}
	}
	assertPrivate(b)
	note := crypto.Opaque()
	day := obj{"date": "2000-01-12", "note": note, "spotting": true, "pain": 10, "symptoms": []string{"x"}, "mood": "y", "flow": "z", "impact": "w"}
	save := obj{"owner_id": owner, "revision": 0, "paused": false, "periods": []obj{{"start": "2000-01-01", "end": "2000-01-03"}}, "days": []obj{day}}
	for _, field := range []string{"owner_id", "revision", "periods", "days", "paused"} {
		val := save[field]
		delete(save, field)
		s.request("PUT", "/cycle", a, save, 400)
		save[field] = nil
		s.request("PUT", "/cycle", a, save, 400)
		save[field] = val
	}
	save["owner_id"] = otherID
	s.request("PUT", "/cycle", a, save, 403)
	s.request("PUT", "/cycle", b, save, 403)
	save["owner_id"] = owner
	save["sharing"] = true
	s.request("PUT", "/cycle", a, save, 400)
	delete(save, "sharing")
	s.request("PUT", "/cycle", a, save, 200)
	s.request("PUT", "/cycle", a, save, 409)
	view := s.request("GET", "/cycle", a, nil, 200)
	if view["days"].([]any)[0].(map[string]any)["note"] != note || view["revision"] != float64(1) {
		t.Fatal("private snapshot did not round-trip")
	}
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	assertPrivate(b)
	grant := obj{"owner_id": owner, "revision": 1, "couple_id": "wrong", "enabled": true}
	s.request("PUT", "/cycle/share", a, grant, 409)
	grant["couple_id"] = cid
	s.request("PUT", "/cycle/share", b, grant, 403)
	grant["owner_id"] = otherID
	s.request("PUT", "/cycle/share", b, grant, 403)
	grant["owner_id"] = owner
	delete(grant, "enabled")
	s.request("PUT", "/cycle/share", a, grant, 400)
	grant["enabled"] = true
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	socket, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	t.Cleanup(func() { check(t, socket.CloseNow()) })
	readSignal := func(kind string) {
		t.Helper()
		var ev obj
		check(t, wsjson.Read(ctx, socket, &ev))
		if len(ev) != 1 || ev["type"] != kind {
			t.Fatal("unexpected socket payload")
		}
	}
	barrier := func() {
		check(t, wsjson.Write(ctx, socket, obj{"type": "ping"}))
		readSignal("pong")
	}
	barrier()
	s.request("PUT", "/cycle/share", a, grant, 200)
	readSignal("cycle.changed")
	assertPrivate(a)
	assertPrivate(c)
	shared := s.request("GET", "/cycle/partner", b, nil, 200)
	if len(shared) != 3 || shared["authorized"] != true || shared["prediction_allowed"] != true {
		t.Fatal("partner projection fields")
	}
	period := shared["periods"].([]any)[0].(map[string]any)
	if len(period) != 2 || period["start"] != "2000-01-01" || period["end"] != "2000-01-03" {
		t.Fatal("partner period projection")
	}
	save["revision"] = 2
	day["note"] = crypto.Opaque()
	s.request("PUT", "/cycle", a, save, 200)
	barrier()
	save["revision"] = 3
	save["paused"] = true
	save["periods"] = []obj{{"start": "2000-01-01"}}
	s.request("PUT", "/cycle", a, save, 200)
	readSignal("cycle.changed")
	if s.request("GET", "/cycle/partner", b, nil, 200)["prediction_allowed"] != false {
		t.Fatal("pause did not propagate")
	}
	grant["enabled"] = false
	grant["revision"] = 4
	s.request("PUT", "/cycle/share", a, grant, 200)
	readSignal("cycle.changed")
	assertPrivate(b)
	grant["enabled"] = true
	grant["revision"] = 5
	s.request("PUT", "/cycle/share", a, grant, 200)
	readSignal("cycle.changed")
	s.request("POST", "/couple/unbind", b, nil, 200)
	readSignal("cycle.changed")
	assertPrivate(b)
	view = s.request("GET", "/cycle", a, nil, 200)
	if view["sharing"] != false || view["revision"] != float64(7) || len(view["days"].([]any)) != 1 {
		t.Fatal("cooling lost private history or grant")
	}
	grant["revision"] = 7
	s.request("PUT", "/cycle/share", a, grant, 409)
	save["revision"] = 7
	save["periods"] = []obj{}
	save["days"] = []obj{}
	s.request("PUT", "/cycle", a, save, 200)
	s.request("POST", "/couple/unbind/cancel", a, nil, 200)
	assertPrivate(b)
	view = s.request("GET", "/cycle", a, nil, 200)
	if len(view["periods"].([]any)) != 0 || len(view["days"].([]any)) != 0 || view["sharing"] != false {
		t.Fatal("delete or revocation lost")
	}
}
