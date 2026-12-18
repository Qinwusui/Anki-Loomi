package httpapi

import (
	"testing"
	"time"
)

// TestScheduledAccess exercises upload privacy, ownership, cancellation and replay on HTTP.
func TestScheduledAccess(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	id := attachmentID(t)
	meta := obj{"couple_id": cid, "client_msg_id": id, "part_index": 0, "kind": "file", "name": "clip.mp4", "mime": "audio/mp4"}
	mid := s.postPart(a, meta, nil, []byte("fixture"), 200)["media_id"].(string)
	v := obj{"couple": cid, "action": "create", "id": id, "kind": "voice", "due": time.Now().Unix() + 120, "media": mid}
	const path = "/chat/scheduled"
	s.request("POST", path, a, v, 200)
	if len(s.request("GET", path, b, nil, 200)["items"].([]any)) != 0 {
		t.Fatal("partner saw draft")
	}
	s.request("GET", "/media/sign/"+mid, b, nil, 404)
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": id, "msg_type": "text", "content_md": "x"}, 409)
	v["action"] = "cancel"
	v["revision"] = 1
	s.request("POST", path, b, v, 409)
	s.request("POST", path, a, v, 200)
	s.mediaFiles(0)
	// A stale device cannot fall back to ordinary chat after cancellation.
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": id, "msg_type": "text", "content_md": "x"}, 409)
	s.request("POST", "/chat/messages?couple_id=other", a, obj{"client_msg_id": attachmentID(t), "msg_type": "text", "content_md": "x"}, 403)
	v["action"] = "create"
	v["revision"] = 0
	s.request("POST", path, a, v, 409)
}
