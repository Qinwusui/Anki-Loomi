package httpapi

import "testing"

// History is authorized independently of /bots and never opens another couple.
func TestBotRelationshipRoutes(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	for _, path := range []string{"/bots/profiles", "/bots/weekly"} {
		rows := s.request("GET", path+"?couple="+cid, b, nil, 200)["rows"].([]any)
		if len(rows) != 0 {
			t.Fatal("unexpected records")
		}
		s.request("GET", path+"?couple=wrong", a, nil, 403)
	}
	s.request("POST", "/bots/profiles", a, obj{"couple": cid, "id": "missing"}, 400)
	s.request("POST", "/bots/profiles", a, obj{"couple": cid, "id": "missing", "text": ""}, 404)
	s.request("POST", "/couple/unbind", b, nil, 200)
	s.request("GET", "/bots/weekly?couple="+cid, a, nil, 403)
}
