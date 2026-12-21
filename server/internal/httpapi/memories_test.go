package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestMemories exercises authenticated ownership, revocation and bilateral consent over HTTP.
func TestMemories(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	pair := s.request("GET", "/couple", a, nil, 200)["id"]
	call := func(who string, q obj, status int) obj {
		q["couple"] = pair
		return s.request("POST", "/memories", who, q, status)
	}
	list := obj{"action": "List"}
	call("", list, 401)
	call(c, list, 403)
	call(a, obj{"action": "List", "sender_id": "b"}, 400)
	send := func(who, text string) string {
		return s.request("POST", "/chat/messages", who, obj{"client_msg_id": attachmentID(t), "msg_type": "markdown", "content_md": text}, 200)["id"].(string)
	}
	other := send(b, "我喜欢蓝色")
	for _, text := range []string{"我喜欢吃苹果，因为我低血糖", "我不吃花生会过敏", "约好明天去复诊", "我的预产期是5月1日", "我喜欢阿司匹林", "/我喜欢蓝色", "[[loomi:nudge]]", "我喜欢蓝色？", "我的生日是2月30日", "我喜欢蓝色\n我不吃辣"} {
		send(a, text)
	}
	id := send(a, "我喜欢喝咖啡。")
	send(a, "我不吃香菜")
	send(a, "我的生日是5月20日")
	send(a, "我们约好周六一起看电影")
	s.request("POST", "/chat/messages", a, obj{"client_msg_id": attachmentID(t), "msg_type": "text", "content_md": "我喜欢蓝色", "quote_msg_id": other}, 200)
	page := call(a, list, 200)
	rows := page["suggestions"].([]any)
	if len(rows) != 4 || len(page["shared"].([]any)) != 0 {
		t.Fatal("unexpected candidate count", len(rows))
	}
	for i, k := range []string{"Promise", "Date", "Avoid", "Preference"} {
		if rows[i].(map[string]any)["value"].(map[string]any)["kind"] != k {
			t.Fatal("wrong kind", i)
		}
	}
	// Recall strips the foreign key from a text reply but must never turn it into a candidate.
	s.request("POST", "/chat/messages/"+other+"/recall", b, nil, 200)
	if len(call(a, list, 200)["suggestions"].([]any)) != 4 {
		t.Fatal("former quote became ordinary text")
	}
	verify := obj{"action": "Verify", "id": id}
	call(b, verify, 409)
	call(a, verify, 200)
	s.request("POST", "/chat/messages/"+id+"/recall", a, nil, 200)
	call(a, verify, 409)
	if len(call(a, list, 200)["suggestions"].([]any)) != 3 {
		t.Fatal("recalled source")
	}
	key := uuid.NewString()
	value := obj{"kind": "Avoid", "text": "不吃香菜"}
	proposal := obj{"action": "Propose", "id": key, "value": value}
	call(a, obj{"action": "Propose", "id": key, "value": value, "source": other}, 400)
	call(a, obj{"action": "Propose", "id": key, "value": obj{"kind": "Health", "text": "手填", "until": 1}}, 400)
	call(a, proposal, 200)
	accept := obj{"action": "Accept", "id": key}
	call(a, accept, 409)
	call(c, accept, 403)
	pending := call(b, list, 200)["shared"].([]any)[0].(map[string]any)
	if pending["accepted"] != false || pending["mine"] != false || pending["source"] != nil {
		t.Fatal("proposal projection")
	}
	call(b, obj{"action": "Accept", "id": key, "value": value}, 400)
	call(b, accept, 200)
	if call(a, list, 200)["shared"].([]any)[0].(map[string]any)["accepted"] != true {
		t.Fatal("consent missing")
	}
	call(b, obj{"action": "Revoke", "id": key}, 200)
	call(a, proposal, 409)
	call(b, accept, 409)
	if len(call(a, list, 200)["shared"].([]any)) != 0 {
		t.Fatal("revoked memory resurrected")
	}
	s.request("POST", "/couple/unbind", a, nil, 200)
	call(b, list, 403)
}
