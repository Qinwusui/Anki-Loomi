package httpapi

import "testing"

// A stale confirmation or a command from a different session cannot accept a new place.
func TestMeetingConsent(t *testing.T) {
	s := setup(t)
	const path = "/location/meeting"
	a, b := token(s.login("a")), token(s.login("b"))
	s.request("GET", path, a, nil, 403)
	s.pair(a, b)
	first := s.request("GET", path, a, nil, 200)
	peer := s.request("GET", path, b, nil, 200)
	if first["confirmed"] != false || first["trend"] != false || first["place"] != nil {
		t.Fatal("enabled by default")
	}
	cmd := obj{"action": "propose", "couple_id": first["couple_id"], "user_id": first["user_id"], "version": first["version"], "place": obj{"name": "park", "latitude": 21.3, "longitude": 127.1, "radius": 100}}
	s.request("PUT", path, b, cmd, 409)
	draft := s.request("PUT", path, a, cmd, 200)
	delete(cmd, "place")
	cmd["action"] = "confirm"
	cmd["user_id"] = peer["user_id"]
	s.request("PUT", path, b, cmd, 409)
	cmd["version"] = draft["version"]
	cmd["user_id"] = first["user_id"]
	s.request("PUT", path, a, cmd, 409)
	cmd["user_id"] = peer["user_id"]
	active := s.request("PUT", path, b, cmd, 200)
	if active["confirmed"] != true || active["trend"] != false {
		t.Fatal("consents conflated")
	}
	cmd["version"], cmd["action"] = active["version"], "enable"
	s.request("PUT", path, b, cmd, 409)
	cmd["action"], cmd["place"] = "propose", obj{"name": "new", "latitude": 91, "longitude": 1, "radius": 100}
	s.request("PUT", path, b, cmd, 400)
	cmd["place"] = obj{"name": "new", "latitude": 21.3, "longitude": 127.1, "radius": 100}
	replaced := s.request("PUT", path, b, cmd, 200)
	if replaced["confirmed"] != false || replaced["mine"] != true {
		t.Fatal("replacement inherited confirmation")
	}
	delete(cmd, "place")
	cmd["action"], cmd["version"] = "remove", replaced["version"]
	if s.request("PUT", path, b, cmd, 200)["place"] != nil {
		t.Fatal("place retained")
	}
}

// Consent changes cross sessions only by fetching the new generation. Location changes stop recording.
func TestMeetingSeparateTrendAuthorization(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	const path = "/location/meeting"
	read := func(tok string) obj { return s.request("GET", path, tok, nil, 200) }
	cid := read(a)["couple_id"]
	for _, tok := range []string{a, b} {
		s.request("PUT", "/location/share", tok, obj{"couple_id": cid, "mode": "precise", "revision": 0}, 200)
	}
	send := func(tok string, view obj, action string, status int) obj {
		cmd := obj{"couple_id": cid, "user_id": view["user_id"], "version": view["version"], "action": action}
		if action == "disable" && view["round"] != nil {
			cmd["round"] = view["round"]
		}
		return s.request("PUT", path, tok, cmd, status)
	}
	stale := read(b)
	after := send(a, read(a), "enable", 200)
	if after["trend_mine"] != true || after["trend"] != false || after["place"] != nil {
		t.Fatal("single approval granted history or location")
	}
	send(a, after, "enable", 409)
	send(b, stale, "enable", 409)
	if send(b, read(b), "enable", 200)["trend"] != true || read(a)["trend"] != true {
		t.Fatal("missing mutual consent")
	}
	send(a, after, "disable", 200)
	if read(a)["trend"] != false {
		t.Fatal("stale version blocked revocation")
	}
	send(a, after, "enable", 409)
	send(b, read(b), "enable", 200)
	send(a, read(a), "enable", 200)
	send(a, after, "disable", 409)
	if read(a)["trend"] != true {
		t.Fatal("a delayed revocation erased a later agreement")
	}
	s.request("PUT", "/location/share", a, obj{"couple_id": cid, "mode": "city", "revision": 1}, 200)
	send(b, read(b), "enable", 409)
}
