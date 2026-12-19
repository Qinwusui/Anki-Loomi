package httpapi

import (
	"testing"
	"time"
)

// TestChatFocus checks authenticated membership, one invitation, consent and recall.
func TestChatFocus(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"].(string)
	id := s.request("POST", "/chat/messages", a, obj{"client_msg_id": attachmentID(t), "msg_type": "text", "content_md": "secret"}, 200)["id"].(string)
	path := "/chat/focus"
	get := func(actor string) obj { return s.request("GET", path+"?couple="+cid, actor, nil, 200) }
	due := time.Now().Unix() + 3600
	action := func(actor, op string, when int64, code int) {
		s.request("POST", path, actor, obj{"couple": cid, "message": id, "action": op, "at": when}, code)
	}
	s.request("GET", path+"?couple="+cid, c, nil, 403)
	action(c, "pin", 0, 403)
	action(a, "pin", 0, 200)
	if len(get(b)["pins"].([]any)) != 1 {
		t.Fatal("missing shared pin")
	}
	action(b, "unpin", 0, 200)
	action(a, "pin", 1, 400)
	action(a, "pin", due, 200)
	action(a, "invite", due, 200)
	action(a, "accept", 0, 409)
	action(b, "claim", 0, 409)
	row := get(b)["invites"].([]any)[0].(map[string]any)
	if row["state"] != "pending" || row["content_md"] != nil || row["sender"] == nil {
		t.Fatal("unexpected invitation projection")
	}
	action(b, "accept", 0, 200)
	action(b, "claim", 0, 409)
	action(b, "decline", 0, 409)
	action(b, "invite", due, 200)
	action(a, "decline", 0, 200)
	action(b, "cancel", 0, 409)
	action(b, "dismiss", 0, 200)
	action(a, "invite", due, 409)
	action(b, "invite", due, 409)
	s.request("POST", "/chat/messages/"+id+"/recall", a, nil, 200)
	action(a, "pin", 0, 409)
	action(a, "invite", due, 409)
	if len(get(b)["pins"].([]any))+len(get(a)["invites"].([]any)) != 0 {
		t.Fatal("recall leaked references")
	}
	// The recalled invitation still used a slot. Each sender has a separate quota.
	for i := 1; i <= 10; i++ {
		id = s.request("POST", "/chat/messages", a, obj{"client_msg_id": attachmentID(t), "msg_type": "text", "content_md": "next"}, 200)["id"].(string)
		if i == 10 {
			action(a, "invite", due, 429)
			action(b, "invite", due, 200)
		} else {
			action(a, "invite", due, 200)
		}
	}
}
