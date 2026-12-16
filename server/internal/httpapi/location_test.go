package httpapi

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/geocode"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/ws"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
)

// TestLocationConsentAndSignals exercises account-scoped revocation, pair gating and legacy WS writes.
func TestLocationConsentAndSignals(t *testing.T) {
	s := setup(t)
	s.api.Geo = fakeLocator{city: "上海"}
	a, b := token(s.login("a")), token(s.login("b"))
	s.request("GET", "/location/share", a, nil, 403)
	s.pair(a, b)
	other := token(s.request("POST", "/auth/login", "", obj{"email": "a@example.org", "password": s.pw, "device_id": "tablet"}, 200))
	st := s.request("GET", "/location/share", a, nil, 200)
	cid := st["couple_id"].(string)
	if st["mode"] != "off" || st["revision"] != float64(0) {
		t.Fatal("not opt-in")
	}
	set := func(tok, mode string, rev int, status int) obj {
		t.Helper()
		return s.request("PUT", "/location/share", tok, obj{"couple_id": cid, "mode": mode, "revision": rev}, status)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	c, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + a}, "X-Loomi-Location": {"2"}}})
	check(t, err)
	t.Cleanup(func() { check(t, c.CloseNow()) })
	send := func(kind string, data obj) {
		t.Helper()
		check(t, wsjson.Write(ctx, c, obj{"type": kind, "data": data}))
	}
	read := func(kind string) obj {
		t.Helper()
		var ev ws.Event
		check(t, wsjson.Read(ctx, c, &ev))
		if ev.Type != kind || ev.Couple != cid {
			t.Fatalf("unexpected event %s", ev.Type)
		}
		return ev.Data.(map[string]any)
	}
	send("location.focus", obj{"foreground": true, "viewing": true, "latitude": 15})
	focus := read("location.focus")
	if focus["foreground"] != true || focus["viewing"] != true || len(focus) != 2 {
		t.Fatal("unexpected focus payload")
	}
	now := time.Now().Unix()
	f := obj{"couple_id": cid, "revision": 1, "latitude": 31.23, "longitude": 121.47, "location_accuracy": 18,
		"geofence_label": "home", "sampled_at": now, "temp_c": 12, "weather_summary": "rain"}
	put := func(status int) obj { t.Helper(); return s.request("PUT", "/location/fix", a, f, status) }
	put(409)
	set(a, "invalid", 0, 400)
	set(a, "precise", 0, 200)
	if p := read("presence.location"); p["location_revision"] != float64(1) || p["sampled_at"] != float64(0) {
		t.Fatal("missing initial consent")
	}
	set(other, "city", 0, 409)
	f["sampled_at"] = now - 121
	put(409)
	f["sampled_at"] = now + 3600
	put(409)
	f["sampled_at"] = now
	f["couple_id"] = "previous"
	put(409)
	f["couple_id"] = cid
	put(200)
	if read("presence.location")["latitude"] != 31.23 {
		t.Fatal("missing precise update")
	}
	// The same pair simultaneously uses an old partner device without expiry support.
	legacy, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, err)
	t.Cleanup(func() { check(t, legacy.CloseNow()) })
	legacyRead := func(kind string) obj {
		t.Helper()
		var ev ws.Event
		check(t, wsjson.Read(ctx, legacy, &ev))
		if ev.Type != kind {
			t.Fatalf("legacy got %s, want %s", ev.Type, kind)
		}
		if kind == "pong" {
			return nil
		}
		return ev.Data.(map[string]any)
	}
	check(t, wsjson.Write(ctx, legacy, obj{"type": "ping"}))
	legacyRead("pong")
	send("location.focus", obj{"foreground": true, "viewing": true})
	read("location.focus")
	assertLegacy := func(p obj, battery float64) {
		t.Helper()
		if p["battery_pct"] != battery || p["couple_id"] != cid || p["fuzzy_distance_only"] != true {
			t.Fatal("legacy status missing")
		}
		for _, field := range []string{"latitude", "longitude", "location_accuracy", "city", "weather_summary", "temp_c", "geofence_label", "sampled_at", "location_mode", "location_revision"} {
			if _, present := p[field]; present {
				t.Fatalf("legacy included %s", field)
			}
		}
	}
	assertLegacy(s.request("PUT", "/presence", a, obj{"latitude": 12, "longitude": 45, "fuzzy_distance_only": true, "battery_pct": 58}, 200), 58)
	assertLegacy(s.request("GET", "/presence/me", a, nil, 200), 58)
	assertLegacy(s.request("GET", "/presence/partner", b, nil, 200), 58)
	assertLegacy(s.requestVersion("GET", "/presence/partner", b, nil, 200, "1"), 58)
	assertLegacy(legacyRead("presence.status"), 58)
	if p := read("presence.status"); p["latitude"] != 31.23 || p["battery_pct"] != float64(58) {
		t.Fatal("legacy REST changed fix")
	}
	if p := s.requestVersion("PUT", "/presence", a, obj{"battery_pct": 63}, 200, "2"); p["latitude"] != 31.23 {
		t.Fatal("missing v2 status location")
	}
	read("presence.status")
	assertLegacy(legacyRead("presence.status"), 63)
	send("presence.status", obj{"latitude": 16, "longitude": 75, "city": "fake", "battery_pct": 65})
	if p := read("presence.status"); p["latitude"] != 31.23 || p["city"] != "上海" || p["battery_pct"] != float64(65) {
		t.Fatal("legacy WS changed fix")
	}
	set(other, "city", 1, 200)
	assertLegacy(legacyRead("presence.status"), 65)
	assertLegacy(legacyRead("presence.status"), 65)
	if p := read("presence.location"); p["latitude"] != nil || p["geofence_label"] != "" || p["city"] != "" || p["location_revision"] != float64(2) {
		t.Fatal("downgrade leaked fix")
	}
	put(409)
	f["revision"] = 2
	put(400)
	f["latitude"], f["longitude"] = 31.2, 121.5
	for _, p := range []obj{put(200), read("presence.location"), s.requestVersion("GET", "/presence/partner", b, nil, 200, "2")} {
		if p["latitude"] != nil || p["longitude"] != nil || p["location_accuracy"] != float64(0) || p["geofence_label"] != "" || p["city"] != "上海" || p["location_mode"] != "city" {
			t.Fatal("city projection disclosed extra detail")
		}
	}
	set(other, "off", 0, 200)
	assertLegacy(legacyRead("presence.status"), 65)
	assertLegacy(legacyRead("presence.status"), 65)
	if p := read("presence.location"); p["location_mode"] != "off" || p["location_revision"] != float64(3) || p["weather_summary"] != "" || p["city"] != "" {
		t.Fatal("revocation not reflected")
	}
	if set(other, "off", 0, 200)["revision"] != float64(4) {
		t.Fatal("repeated revoke did not fence stale edits")
	}
	read("presence.location")
	put(409)
	set(a, "precise", 3, 409)
	s.request("POST", "/couple/unbind", b, nil, 200)
	var invalidation obj
	check(t, wsjson.Read(ctx, c, &invalidation))
	if len(invalidation) != 1 || invalidation["type"] != "cycle.changed" {
		t.Fatal("expected uniform unbind signal")
	}
	read("presence.location")
	read("presence.location")
	if set(a, "off", 0, 200)["revision"] != float64(6) {
		t.Fatal("could not revoke during cooling")
	}
	read("presence.location")
	send("location.focus", obj{"foreground": true})
	var denied ws.Event
	check(t, wsjson.Read(ctx, c, &denied))
	if denied.Type != "error" || denied.Data != "cooling_off" {
		t.Fatal("focus reached cooling partner")
	}
}

// revokingLocator deterministically interleaves another device's revocation with in-flight geocoding.
type revokingLocator struct {
	pairs    store.Couples
	uid, cid string
}

func (l revokingLocator) City(ctx context.Context, _ config.Settings, _, _ float64, authorize geocode.BeforeProvider) (string, error) {
	if err := authorize(ctx); err != nil {
		return "", err
	}
	_, _, err := l.pairs.ChangeLocationShare(ctx, l.uid, store.LocationShare{CoupleID: l.cid, Mode: store.LocationOff})
	return "city", err
}

// TestLocationRevokedDuringLookup proves preflight alone is insufficient and invalid retries skip providers.
func TestLocationRevokedDuringLookup(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	p := s.request("GET", "/couple", a, nil, 200)
	cid := p["id"].(string)
	s.api.Geo = revokingLocator{pairs: s.db, uid: p["user_a_id"].(string), cid: cid}
	s.request("PUT", "/location/share", a, obj{"couple_id": cid, "mode": "precise"}, 200)
	for range 2 {
		s.request("PUT", "/location/fix", a, obj{"couple_id": cid, "revision": 1, "latitude": 23, "longitude": 120, "sampled_at": time.Now().Unix()}, 409)
	}
	row := s.requestVersion("GET", "/presence/partner", b, nil, 200, "2")
	if row["location_mode"] != "off" || row["location_revision"] != float64(2) || row["latitude"] != nil || row["sampled_at"] != float64(0) {
		t.Fatal("stale request reached provider or restored a revoked location")
	}
}
