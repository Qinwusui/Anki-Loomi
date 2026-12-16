package httpapi

import (
	"encoding/json"
	"net/http"
	"testing"
)

// TestBasemapCredential checks the authenticated route without accessing the real provider.
func TestBasemapCredential(t *testing.T) {
	s := setup(t)
	const path = "/meta/basemap"
	token := token(s.login("a"))
	s.request("GET", path, token, nil, 503)
	s.api.Config.BasemapKey = "fake-tile-credential"
	s.request("GET", path, "", nil, 401)
	s.request("GET", path, "invalid", nil, 401)
	req, err := http.NewRequest(http.MethodGet, s.server.URL+"/api/v1"+path, nil)
	check(t, err)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := s.server.Client().Do(req)
	check(t, err)
	defer func() { check(t, resp.Body.Close()) }()
	var data obj
	check(t, json.NewDecoder(resp.Body).Decode(&data))
	if resp.StatusCode != 200 || resp.Header.Get("Cache-Control") != "private, no-store" ||
		len(data) != 1 || data["key"] != s.api.Config.BasemapKey {
		t.Fatal("invalid tile credential response")
	}
	if _, ok := s.request("GET", "/meta/sources", token, nil, 200)["key"]; ok {
		t.Fatal("tile credential included in general provider metadata")
	}
}
