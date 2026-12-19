package httpapi

import (
	"testing"

	"github.com/google/uuid"
)

// TestWhiteboard checks authorization, replay, versioned consent and original stroke ownership on forks.
func TestWhiteboard(t *testing.T) {
	s := setup(t)
	a, b, c := token(s.login("a")), token(s.login("b")), token(s.login("c"))
	s.pair(a, b)
	info := s.request("GET", "/couple", a, nil, 200)
	pair := info["id"].(string)
	board, stroke := uuid.NewString(), uuid.NewString()
	post := func(u string, cmd obj, expected int) obj {
		t.Helper()
		return s.request("POST", "/ldr/board", u, obj{"couple": pair, "op": cmd}, expected)
	}
	post(c, nil, 403)
	s.request("POST", "/ldr/board", a, obj{"couple": uuid.NewString()}, 403)
	post(a, obj{"kind": "create", "board": board, "id": board, "name": "一起画"}, 200)
	draw := obj{"kind": "draw", "board": board, "id": stroke, "points": []int{0, 1002000}, "width": 5, "color": 1}
	draw["actor"] = info["user_b_id"]
	post(a, draw, 400)
	delete(draw, "actor")
	post(a, draw, 200)
	post(a, draw, 200)
	post(b, draw, 409)
	draw["color"] = 2
	post(a, draw, 409)
	draw["points"] = []int{1002001}
	post(a, draw, 400)
	action := func(kind string, base int) obj {
		if base >= 7 {
			return obj{"kind": kind, "board": board, "id": uuid.NewString(), "base": base, "epoch": 6}
		}
		return obj{"kind": kind, "board": board, "id": uuid.NewString(), "base": base}
	}
	undo := action("undo", 0)
	undo["target"] = stroke
	post(b, undo, 403)
	post(a, action("ask", 1), 409)
	post(a, action("ask", 2), 200)
	post(a, action("clear", 3), 403)
	late := action("clear", 3)
	draw2 := action("draw", 0)
	draw2["points"] = []int{7}
	draw2["width"] = 10
	post(b, draw2, 200)
	post(b, late, 409)
	post(b, action("clear", 4), 409)
	post(b, action("ask", 4), 200)
	clear := action("clear", 5)
	post(a, clear, 200)
	post(a, clear, 200)
	post(b, late, 409)
	post(b, draw2, 200)
	draw2["id"] = uuid.NewString()
	post(b, draw2, 409)
	draw2["epoch"] = 6
	post(b, draw2, 200)
	id := uuid.NewString()
	fork := obj{"kind": "create", "board": id, "id": id, "source": board, "base": 2, "name": "副本"}
	post(b, fork, 200)
	undo["board"] = id
	post(b, undo, 403)
	undo["kind"] = "erase"
	post(b, undo, 200)
	undo["id"] = uuid.NewString()
	post(a, undo, 409)
	rows := post(a, nil, 200)["rows"].([]any)
	if len(rows) != 9 || rows[8].(map[string]any)["actor"] == rows[1].(map[string]any)["actor"] {
		t.Fatal("lost history or actor")
	}
	post(a, action("ask", 7), 200)
	post(b, action("reject", 10), 200)
	post(b, action("clear", 10), 409)
	s.request("POST", "/couple/unbind", a, nil, 200)
	post(a, nil, 403)
	post(b, action("ask", 11), 409)
}
