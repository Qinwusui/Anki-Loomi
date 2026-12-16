package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"image"
	"image/jpeg"
	"io"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"github.com/google/uuid"
)

// attachmentID 每个发送任务使用独立的 UUIDv7。
func attachmentID(t *testing.T) string {
	t.Helper()
	id, e := uuid.NewV7()
	check(t, e)
	return id.String()
}

// postPart 以真实 HTTP 测试有序 multipart，以及服务端忽略二进制部分携带的路径。
func (s *suite) postPart(auth string, meta obj, thumb, data []byte, status int) obj {
	s.t.Helper()
	var payload bytes.Buffer
	w := multipart.NewWriter(&payload)
	raw, e := json.Marshal(meta)
	check(s.t, e)
	check(s.t, w.WriteField("meta", string(raw)))
	for _, part := range []struct {
		name string
		data []byte
	}{{"thumb", thumb}, {"file", data}} {
		if part.data == nil {
			continue
		}
		p, e := w.CreateFormFile(part.name, "../../ignored.html")
		check(s.t, e)
		_, e = p.Write(part.data)
		check(s.t, e)
	}
	check(s.t, w.Close())
	req, e := http.NewRequestWithContext(s.t.Context(), "POST", s.server.URL+"/api/v1/chat/media", &payload)
	check(s.t, e)
	req.Header.Set("Content-Type", w.FormDataContentType())
	req.Header.Set("Authorization", "Bearer "+auth)
	resp, e := s.server.Client().Do(req)
	check(s.t, e)
	defer func() { check(s.t, resp.Body.Close()) }()
	if resp.StatusCode != status {
		s.t.Fatalf("upload status = %d, want %d", resp.StatusCode, status)
	}
	var result obj
	check(s.t, json.NewDecoder(resp.Body).Decode(&result))
	return result
}

// mediaFiles 确认上传失败、重试和取消不会残留额外字节。
func (s *suite) mediaFiles(count int) {
	s.t.Helper()
	files, e := os.ReadDir(filepath.Join(s.api.Config.DataDir, "media"))
	check(s.t, e)
	if len(files) != count {
		s.t.Fatalf("media files = %d, want %d", len(files), count)
	}
	for _, f := range files {
		if uuid.Validate(f.Name()) != nil {
			s.t.Fatal("client-selected path")
		}
	}
}

// TestAttachmentLifecycle 验证真实登录、配对、暂存、单次广播、历史、签名下载与撤回。
func TestAttachmentLifecycle(t *testing.T) {
	s := setup(t)
	a, b, c, d := token(s.login("a")), token(s.login("b")), token(s.login("c")), token(s.login("d"))
	s.pair(a, b)
	s.pair(c, d)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	client := attachmentID(t)
	meta := obj{"couple_id": cid, "client_msg_id": client, "part_index": 0, "kind": "file", "name": "文档.html", "mime": "text/html", "duration_ms": 0}
	var thumb bytes.Buffer
	check(t, jpeg.Encode(&thumb, image.NewRGBA(image.Rect(0, 0, 2, 2)), nil))
	file := []byte("<html>local fixture</html>")
	s.postPart("", meta, nil, file, 401)
	s.postPart(c, meta, nil, file, 403)
	ctx, stop := context.WithTimeout(t.Context(), 15*time.Second)
	defer stop()
	socket, _, e := websocket.Dial(ctx, "ws"+strings.TrimPrefix(s.server.URL, "http")+"/ws", &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + b}}})
	check(t, e)
	defer func() { check(t, socket.CloseNow()) }()
	read := func(kind string) obj {
		t.Helper()
		if kind == "pong" {
			check(t, wsjson.Write(ctx, socket, obj{"type": "ping"}))
		}
		var ev obj
		check(t, wsjson.Read(ctx, socket, &ev))
		if ev["type"] != kind {
			t.Fatalf("unexpected event %v, want %s", ev["type"], kind)
		}
		return ev
	}
	read("pong")
	part := s.postPart(a, meta, thumb.Bytes(), file, 200)
	replay := s.postPart(a, meta, thumb.Bytes(), file, 200)
	if !reflect.DeepEqual(part, replay) || part["size_bytes"] != float64(len(file)) || part["name"] != meta["name"] {
		t.Fatal("invalid upload replay")
	}
	s.mediaFiles(2)
	mid, tid := part["media_id"].(string), part["thumb_id"].(string)
	for _, id := range []string{mid, tid} {
		for _, who := range []string{a, b, c} {
			s.request("GET", "/media/sign/"+id, who, nil, 404)
		}
		s.request("POST", "/chat/messages", a, obj{"msg_type": "image", "media_id": id, "client_msg_id": attachmentID(t)}, 404)
		s.request("POST", "/plaza/posts", a, obj{"media_ids": []string{id}}, 404)
		s.request("POST", "/plaza/posts", a, obj{"content_md": "![图](loomi://media/" + id + ")"}, 404)
		s.request("PUT", "/plaza/space", a, obj{"space_cover_media_id": id}, 404)
	}
	send := obj{"couple_id": cid, "message": obj{"client_msg_id": client, "msg_type": "file", "media_id": mid}, "media_ids": []string{mid}}
	s.request("POST", "/chat/media/send", b, send, 400)
	s.request("POST", "/chat/media/send", c, send, 403)
	if len(s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)) != 0 {
		t.Fatal("premature history")
	}
	read("pong")
	row := s.request("POST", "/chat/media/send", a, send, 200)
	if row["msg_type"] != "markdown" || row["media_id"] != nil || row["content_md"] != "[文件] 请升级恋屿查看附件" {
		t.Fatal("file compatibility")
	}
	var list []obj
	check(t, json.Unmarshal([]byte(row["attachments_json"].(string)), &list))
	if !reflect.DeepEqual(list, []obj{part}) {
		t.Fatal("metadata mismatch")
	}
	if !reflect.DeepEqual(map[string]any(row), read("chat.message")["data"]) {
		t.Fatal("websocket differs")
	}
	if !reflect.DeepEqual(row, s.request("POST", "/chat/media/send", a, send, 200)) {
		t.Fatal("retry differs")
	}
	read("pong")
	history := s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)
	if len(history) != 1 || !reflect.DeepEqual(map[string]any(row), history[0]) {
		t.Fatal("offline replay differs")
	}
	s.request("POST", "/chat/media/cancel", a, obj{"couple_id": cid, "client_msg_id": client}, 409)
	links := map[string]string{}
	for id, want := range map[string][]byte{mid: file, tid: thumb.Bytes()} {
		s.request("GET", "/media/sign/"+id, c, nil, 404)
		link := strings.TrimPrefix(s.request("GET", "/media/sign/"+id, b, nil, 200)["url"].(string), "/api/v1")
		links[id] = link
		s.request("GET", link, c, nil, 404)
		s.request("POST", "/chat/messages", b, obj{"msg_type": "image", "media_id": id, "client_msg_id": attachmentID(t)}, 404)
		req, e := http.NewRequestWithContext(ctx, "GET", s.server.URL+"/api/v1"+link, nil)
		check(t, e)
		req.Header.Set("Authorization", "Bearer "+b)
		resp, e := s.server.Client().Do(req)
		check(t, e)
		raw, e := io.ReadAll(resp.Body)
		check(t, e)
		check(t, resp.Body.Close())
		if resp.StatusCode != 200 || !bytes.Equal(raw, want) || resp.Header.Get("X-Content-Type-Options") != "nosniff" {
			t.Fatal("invalid download")
		}
		if id == mid && (resp.Header.Get("Content-Disposition") != "attachment" || resp.Header.Get("Content-Type") != "application/octet-stream") {
			t.Fatal("executable file response")
		}
	}
	s.request("POST", "/chat/messages/"+row["id"].(string)+"/recall", a, nil, 200)
	for id, link := range links {
		s.request("GET", "/media/sign/"+id, b, nil, 404)
		s.request("GET", link, b, nil, 404)
	}
	s.request("POST", "/chat/media/send", a, send, 409)
	s.postPart(a, meta, thumb.Bytes(), file, 409)
	s.mediaFiles(2)
	if s.request("GET", "/chat/messages", b, nil, 200)["rows"].([]any)[0].(map[string]any)["attachments_json"] != nil {
		t.Fatal("recalled metadata visible")
	}
}

// TestAttachmentCancellation 覆盖无效名称、类型、预览、正文和提前或重复取消。
func TestAttachmentCancellation(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	client := attachmentID(t)
	meta := obj{"couple_id": cid, "client_msg_id": client, "part_index": 0, "kind": "image", "mime": "image/jpeg", "name": "a.jpg"}
	var valid bytes.Buffer
	check(t, jpeg.Encode(&valid, image.NewRGBA(image.Rect(0, 0, 1, 1)), nil))
	for _, name := range []string{"../x", "..", "a\\x", "a:x", "b\x00", "c\u202ex", strings.Repeat("a", 256), "\r\n", ""} {
		meta["name"] = name
		s.postPart(a, meta, nil, valid.Bytes(), 400)
	}
	var jpegImage bytes.Buffer
	check(t, jpeg.Encode(&jpegImage, image.NewRGBA(image.Rect(0, 0, 3, 3)), nil))
	imageData := jpegImage.Bytes()
	meta["name"] = "a.jpg"
	s.postPart(a, meta, nil, []byte("fake"), 400)
	s.postPart(a, meta, []byte("fake"), imageData, 400)
	s.postPart(a, meta, append(imageData, make([]byte, maxPreview)...), imageData, 400)
	s.postPart(a, meta, nil, []byte{}, 400)
	meta["part_index"] = 9
	s.postPart(a, meta, nil, imageData, 400)
	meta["part_index"] = 0
	s.mediaFiles(0)
	part := s.postPart(a, meta, imageData, imageData, 200)
	if part["kind"] != "image" {
		t.Fatal("bad image")
	}
	cancel := obj{"couple_id": cid, "client_msg_id": client}
	s.request("POST", "/chat/media/cancel", b, cancel, 200)
	s.mediaFiles(2)
	for i := 0; i < 2; i++ {
		s.request("POST", "/chat/media/cancel", a, cancel, 200)
	}
	s.postPart(a, meta, imageData, imageData, 409)
	s.mediaFiles(0)
}

// zeroStream 从同一小块内存生成任意长度的正文，避免边界测试分配几十 MiB 缓冲。
type zeroStream struct{}

func (zeroStream) Read(p []byte) (int, error) { clear(p); return len(p), nil }

// TestAttachmentLimits 验证 64 MiB 正好可用，超一字节或上传中断后无残留。
func TestAttachmentLimits(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	client := attachmentID(t)
	meta := obj{"couple_id": cid, "client_msg_id": client, "part_index": 0, "kind": "file", "name": "data.bin", "mime": "application/octet-stream"}
	raw, e := json.Marshal(meta)
	check(t, e)
	var parts bytes.Buffer
	w := multipart.NewWriter(&parts)
	check(t, w.WriteField("meta", string(raw)))
	_, e = w.CreateFormFile("file", "data.bin")
	check(t, e)
	prefix := parts.String()
	parts.Reset()
	check(t, w.Close())
	for _, test := range []struct {
		size   int64
		tail   string
		status int
	}{{1 << 20, "", 400}, {maxOriginal + 1, parts.String(), 400}, {maxOriginal, parts.String(), 200}} {
		body := io.MultiReader(strings.NewReader(prefix), io.LimitReader(zeroStream{}, test.size), strings.NewReader(test.tail))
		req, e := http.NewRequestWithContext(t.Context(), "POST", s.server.URL+"/api/v1/chat/media", body)
		check(t, e)
		req.Header.Set("Authorization", "Bearer "+a)
		req.Header.Set("Content-Type", w.FormDataContentType())
		resp, e := s.server.Client().Do(req)
		check(t, e)
		var out obj
		check(t, json.NewDecoder(resp.Body).Decode(&out))
		check(t, resp.Body.Close())
		if resp.StatusCode != test.status {
			t.Fatalf("size %d status = %d", test.size, resp.StatusCode)
		}
		if test.status == 200 {
			if out["size_bytes"] != float64(maxOriginal) {
				t.Fatal("wrong size")
			}
			s.request("POST", "/chat/media/cancel", a, obj{"couple_id": cid, "client_msg_id": client}, 200)
		}
		s.mediaFiles(0)
	}
}

// TestAttachmentInline 验证混合旧草稿和新图片、一致顺序、单独视频及冷静期撤权。
func TestAttachmentInline(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	cid := s.request("GET", "/couple", a, nil, 200)["id"]
	client := attachmentID(t)
	meta := obj{"couple_id": cid, "client_msg_id": client, "part_index": 0, "kind": "image", "mime": "image/png", "name": "a.png"}
	imageData := []byte("\x89PNG\r\n\x1a\nfixture")
	old := s.request("POST", "/media/upload", a, imageData, 200)["id"].(string)
	first := s.postPart(a, meta, nil, imageData, 200)
	meta["part_index"] = 1
	second := s.postPart(a, meta, nil, imageData, 200)
	url := func(id any) string { return "![照片](loomi://media/" + id.(string) + ")" }
	m := obj{"msg_type": "markdown", "client_msg_id": client, "content_md": url(old) + url(first["media_id"])}
	req := obj{"couple_id": cid, "message": m, "media_ids": []any{first["media_id"], second["media_id"]}}
	s.request("POST", "/chat/media/send", a, req, 400)
	m["content_md"] = m["content_md"].(string) + url(second["media_id"])
	row := s.request("POST", "/chat/media/send", a, req, 200)
	var parts []obj
	check(t, json.Unmarshal([]byte(row["attachments_json"].(string)), &parts))
	if !reflect.DeepEqual(parts, []obj{first, second}) {
		t.Fatal("wrong part order")
	}
	meta["client_msg_id"], meta["part_index"], meta["kind"], meta["name"], meta["mime"], meta["duration_ms"] = attachmentID(t), 0, "video", "v.mp4", "video/mp4", 1234
	video := s.postPart(a, meta, nil, []byte("\x00\x00\x00\x18ftypisom"), 200)
	msg := obj{"msg_type": "video", "media_id": video["media_id"], "client_msg_id": meta["client_msg_id"]}
	out := s.request("POST", "/chat/media/send", a, obj{"couple_id": cid, "message": msg, "media_ids": []any{video["media_id"]}}, 200)
	if out["media_id"] != video["media_id"] || video["duration_ms"] != float64(1234) {
		t.Fatal("wrong video metadata")
	}
	path := "/media/sign/" + video["media_id"].(string)
	s.request("GET", path, b, nil, 200)
	s.request("POST", "/couple/unbind", b, nil, 200)
	s.request("GET", path, b, nil, 404)
}
