package httpapi

import (
	"context"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestScopedCycleHTTP verifies both protocol versions against the same live
// grant. Ordered socket pings detect unwanted events without timing guesses.
func TestScopedCycleHTTP(t *testing.T) {
	s := setup(t)
	v2 := func(method, path, tok string, body any, status int) obj {
		t.Helper()
		return s.requestWithProtocol(method, path, tok, body, status, "X-Loomi-Cycle", "2")
	}
	email := "owner@example.org"
	s.request("POST", "/auth/send-code", "", obj{"email": email, "purpose": "register"}, 200)
	owner := s.request("POST", "/auth/register", "", obj{"email": email, "code": s.mail.code, "password": s.pw, "gender": "female"}, 200)["user_id"]
	a := token(s.request("POST", "/auth/login", "", obj{"email": email, "device_id": "phone", "password": s.pw}, 200))
	b := token(s.login("b"))
	outsider := token(s.login("c"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	note := crypto.Opaque()
	day := obj{"date": "2000-01-12", "note": note, "mood": "owner-only", "spotting": true}
	data := obj{"owner_id": owner, "revision": 0, "paused": false, "periods": []obj{{"start": "2000-01-01", "end": "2000-01-08"}}, "days": []obj{day}}
	v2("PUT", "/cycle", a, data, 200)
	grant := obj{"owner_id": owner, "couple_id": cid, "revision": 1, "enabled": true}
	v2("PUT", "/cycle/share", a, grant, 400)
	s.request("PUT", "/cycle/share", a, grant, 200)
	legacy := v2("GET", "/cycle", a, nil, 200)["scope"].(map[string]any)
	if legacy["history"] != "all" || legacy["offset_minutes"] != float64(480) || !reflect.DeepEqual(legacy["fields"], []any{"period", "expected"}) {
		t.Fatal("legacy consent changed")
	}
	if view := v2("GET", "/cycle/partner", b, nil, 200); len(view["days"].([]any)) != 0 || len(view["periods"].([]any)) != 1 || len(view) != 6 {
		t.Fatal("legacy projection broadened")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	socket, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	t.Cleanup(func() { check(t, socket.CloseNow()) })
	signal := func(kind string) {
		t.Helper()
		if kind == "pong" {
			check(t, wsjson.Write(ctx, socket, obj{"type": "ping"}))
		}
		var ev obj
		check(t, wsjson.Read(ctx, socket, &ev))
		if len(ev) != 1 || ev["type"] != kind {
			t.Fatal("unexpected event or data")
		}
	}
	signal("pong")
	scope := obj{"fields": []string{"period", "note"}, "history": "custom", "start": "2000-01-04", "offset_minutes": 480}
	grant["scope"] = scope
	const preview = "/cycle/share/preview"
	v2("PUT", preview, a, grant, 409)
	grant["revision"] = 2
	v2("PUT", preview, "", grant, 401)
	v2("PUT", preview, b, grant, 403)
	grant["couple_id"] = "other"
	v2("PUT", preview, a, grant, 409)
	grant["couple_id"] = cid
	s.request("PUT", preview, a, grant, 400)
	s.request("PUT", "/cycle/share", a, grant, 400)
	s.requestWithProtocol("PUT", "/cycle/share", a, grant, 400, "X-Loomi-Cycle", "3")
	for _, key := range []string{"offset_minutes", "fields", "history", "start"} {
		saved := scope[key]
		delete(scope, key)
		v2("PUT", preview, a, grant, 400)
		scope[key] = saved
	}
	v2("PUT", "/cycle/share", a, grant, 400)
	projected := v2("PUT", preview, a, grant, 200)
	if len(projected) != 6 || projected["visible_from"] != scope["start"] || projected["clipped_start"] != true ||
		projected["periods"].([]any)[0].(map[string]any)["start"] != scope["start"] ||
		!reflect.DeepEqual(projected["days"], []any{map[string]any{"date": day["date"], "note": note}}) {
		t.Fatal("preview leaked fields or original dates")
	}
	if view := v2("GET", "/cycle/partner", b, nil, 200); len(view["days"].([]any)) != 0 {
		t.Fatal("preview or failed save affected read authorization")
	}
	signal("pong")
	grant["notes_confirmed"] = true
	saved := v2("PUT", "/cycle/share", a, grant, 200)
	signal("cycle.changed")
	if saved["revision"] != float64(3) || saved["scope"] == nil || !reflect.DeepEqual(v2("GET", "/cycle/partner", b, nil, 200), projected) {
		t.Fatal("preview differs from actual partner projection")
	}
	v2("PUT", "/cycle/share", a, grant, 409)
	for _, viewer := range []string{a, outsider} {
		view := v2("GET", "/cycle/partner", viewer, nil, 200)
		if view["authorized"] != false || len(view["days"].([]any)) != 0 || len(view["fields"].([]any)) != 0 {
			t.Fatal("unauthorized view")
		}
	}
	if view := s.request("GET", "/cycle/partner", b, nil, 200); len(view) != 3 || view["authorized"] != false || len(view["periods"].([]any)) != 0 {
		t.Fatal("legacy viewer saw custom grant")
	}
	if old := s.request("GET", "/cycle", a, nil, 200); old["scope"] != nil || old["sharing"] != true {
		t.Fatal("legacy owner contract changed")
	}
	oldGrant := obj{"owner_id": owner, "couple_id": cid, "revision": 3, "enabled": true}
	s.request("PUT", "/cycle/share", a, oldGrant, 409)
	data["revision"] = 3
	day["note"] = crypto.Opaque()
	s.request("PUT", "/cycle", a, data, 409)
	day["note"] = note
	day["mood"] = "changed"
	data["paused"] = true
	data["periods"] = []obj{{"start": "1999-12-30", "end": "2000-01-08"}}
	if updated := v2("PUT", "/cycle", a, data, 200); !reflect.DeepEqual(updated["scope"], saved["scope"]) {
		t.Fatal("scope lost during owner edit")
	}
	signal("pong")
	data["revision"] = 4
	day["note"] = crypto.Opaque()
	v2("PUT", "/cycle", a, data, 200)
	signal("cycle.changed")
	grant["revision"] = 5
	grant["notes_confirmed"] = false
	scope["start"] = "2000-01-03"
	v2("PUT", "/cycle/share", a, grant, 400)
	scope["start"] = "2000-01-05"
	v2("PUT", "/cycle/share", a, grant, 200)
	signal("cycle.changed")
	oldGrant["enabled"] = false
	s.request("PUT", "/cycle/share", a, oldGrant, 409)
	oldGrant["revision"] = 6
	s.request("PUT", "/cycle/share", a, oldGrant, 200)
	signal("cycle.changed")
	if view := v2("GET", "/cycle/partner", b, nil, 200); view["authorized"] != false || len(view["days"].([]any)) != 0 {
		t.Fatal("revocation failed")
	}
	grant["revision"] = 7
	v2("PUT", "/cycle/share", a, grant, 400)
	grant["notes_confirmed"] = true
	v2("PUT", "/cycle/share", a, grant, 200)
	signal("cycle.changed")
	s.request("POST", "/couple/unbind", b, nil, 200)
	signal("cycle.changed")
	if v2("GET", "/cycle/partner", b, nil, 200)["authorized"] != false {
		t.Fatal("grant survived cooling")
	}
	s.request("POST", "/couple/unbind/cancel", a, nil, 200)
	if book := v2("GET", "/cycle", a, nil, 200); book["scope"] != nil || book["sharing"] != false || len(book["days"].([]any)) != 1 {
		t.Fatal("cancel restored old consent or lost owner history")
	}
}
