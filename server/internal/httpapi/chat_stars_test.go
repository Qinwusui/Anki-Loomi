package httpapi

import (
	"github.com/google/uuid"
	"net/http"
	"testing"
)

// TestChatStars checks private isolation, compare-and-swap, and recall across both folders.
func TestChatStars(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	base := "/chat/stars"
	get := func(token string) []any {
		return s.request("GET", base+"?couple="+cid, token, nil, 200)["rows"].([]any)
	}
	id := s.request("POST", "/chat/messages", a, obj{"client_msg_id": attachmentID(t), "msg_type": "text", "content_md": "secret"}, 200)["id"].(string)
	req := obj{"couple": cid, "message": id, "tags": "mine"}
	s.request("GET", base+"?couple="+cid, c, nil, 403)
	s.request("GET", "/chat/recalls?couple="+cid, c, nil, 403)
	s.request("POST", base, c, req, 403)
	s.request("POST", base, a, req, 200)
	if len(get(b)) != 0 {
		t.Fatal("private star leaked")
	}
	req["shared"], req["tags"] = true, "together"
	s.request("POST", base, b, req, 200)
	rows := get(b)
	if len(rows) != 1 || len(get(a)) != 2 {
		t.Fatal("folder isolation")
	}
	row := rows[0].(map[string]any)
	if row["tags"] != "together" || row["content_md"] != nil || row["owner"] != nil {
		t.Fatal("unexpected projection")
	}
	s.request("POST", base, a, req, 409)
	req["revision"] = row["revision"]
	req["tags"] = "updated"
	s.request("POST", base, a, req, 200)
	req["remove"] = true
	s.request("POST", base, b, req, 409)
	req["revision"] = get(b)[0].(map[string]any)["revision"]
	s.request("POST", base, b, req, 200)
	if len(get(b)) != 0 || len(get(a)) != 1 {
		t.Fatal("delete crossed scopes")
	}
	delete(req, "revision")
	delete(req, "remove")
	s.request("POST", base, b, req, 200)
	s.request("POST", "/chat/messages", b, obj{"client_msg_id": attachmentID(t), "msg_type": "quote", "quote_msg_id": id, "content_md": "reply"}, 200)
	s.request("POST", "/chat/messages/"+id+"/recall", a, nil, 200)
	s.request("POST", base, b, req, 409)
	if len(get(a))+len(get(b)) != 0 {
		t.Fatal("recall left stars")
	}
	if s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)[1].(map[string]any)["quote_msg_id"] != nil {
		t.Fatal("dangling quote")
	}
	if len(s.request("GET", "/chat/recalls?couple="+cid, b, nil, 200)["rows"].([]any)) != 1 {
		t.Fatal("missing reconnect tombstone")
	}
}

// TestPairAbsenceProof distinguishes an authenticated absence from generic or stale 404s.
func TestPairAbsenceProof(t *testing.T) {
	s := setup(t)
	a := s.login("a")
	tokenA := token(a)
	checkProof := func(path, auth string, status int, want bool) {
		req, err := http.NewRequestWithContext(t.Context(), "GET", s.server.URL+"/api/v1"+path, nil)
		check(t, err)
		nonce := uuid.NewString()
		req.Header.Set("Authorization", "Bearer "+auth)
		req.Header.Set("X-Loomi-Pair-Check", nonce)
		res, err := http.DefaultClient.Do(req)
		check(t, err)
		defer func() { check(t, res.Body.Close()) }()
		proof := res.Header.Get("X-Loomi-Unpaired")
		if res.StatusCode != status || (want && (proof != nonce || res.Header.Get("Cache-Control") != "no-store")) || (!want && proof != "") {
			t.Fatal("untrusted absence proof", res.StatusCode)
		}
	}
	checkProof("/couple", tokenA, 404, true)
	checkProof("/couple", "", 401, false)
	checkProof("/unknown", tokenA, 404, false)
	s.pair(tokenA, token(s.login("b")))
	checkProof("/couple", tokenA, 200, false)
}
