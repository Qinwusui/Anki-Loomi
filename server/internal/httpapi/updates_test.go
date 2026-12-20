package httpapi

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"mime/multipart"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"google.golang.org/protobuf/encoding/protowire"
)

const updateAdmin = "/admin/updates"

// testSigner signs actual protobuf bytes independently of server serialization.
func testSigner(t *testing.T) func([]byte, uint64, uint64) ([]byte, []byte) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	check(t, err)
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(42), NotAfter: time.Now().Add(time.Hour)}
	cert, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, key.Public(), key)
	check(t, err)
	t.Setenv("LOOMI_RELEASE_CERT_SHA256", fmt.Sprintf("%x", sha256.Sum256(cert)))
	return func(file []byte, version, patch uint64) (config, withdrawal []byte) {
		var payload []byte
		field := func(number protowire.Number, value string) {
			payload = protowire.AppendString(protowire.AppendTag(payload, number, 2), value)
		}
		num := func(number protowire.Number, value uint64) {
			payload = protowire.AppendVarint(protowire.AppendTag(payload, number, 0), value)
		}
		digest := fmt.Sprintf("%x", sha256.Sum256(file))
		num(1, version)
		field(2, "1.0")
		start := protowire.Number(3)
		if patch > 0 {
			num(7, patch)
			field(12, "force")
			if string(file) != "unchecked" {
				field(16, strings.Repeat("a", 64))
			}
			start = 9
		}
		field(start, "/api/updates/files/"+digest)
		num(start+1, uint64(len(file)))
		field(start+2, digest)
		field(6, "更新")
		field(8, "base")
		field(13, "release")
		field(15, "com.anki.loomi")
		sign := func() []byte {
			sum := sha256.Sum256(payload)
			sig, e := ecdsa.SignASN1(rand.Reader, key, sum[:])
			check(t, e)
			var result []byte
			for i, v := range [][]byte{payload, sig, cert} {
				result = protowire.AppendBytes(protowire.AppendTag(result, protowire.Number(i+1), 2), v)
			}
			return result
		}
		config = sign()
		num(14, 1)
		return config, sign()
	}
}

// updateHTTP runs raw protobuf and multipart endpoints through the actual router.
func (s *suite) updateHTTP(method, path, bearer, contentType string, body io.Reader, status int) []byte {
	s.t.Helper()
	r, err := http.NewRequestWithContext(s.t.Context(), method, s.server.URL+path, body)
	check(s.t, err)
	r.Header.Set("Content-Type", contentType)
	if bearer != "" {
		r.Header.Set("Authorization", "Bearer "+bearer)
	}
	if strings.Contains(path, "/files/") {
		r.Header.Set("Range", "bytes=1-3")
	}
	resp, err := s.server.Client().Do(r)
	check(s.t, err)
	defer func() { check(s.t, resp.Body.Close()) }()
	data, err := io.ReadAll(resp.Body)
	check(s.t, err)
	if resp.StatusCode != status {
		s.t.Fatalf("%s got %d want %d", path, resp.StatusCode, status)
	}
	return data
}

// uploadUpdate accepts the artifact first, as emitted by common HTTP libraries.
func (s *suite) uploadUpdate(bearer string, file, config, withdrawal []byte, status int) {
	s.t.Helper()
	var b bytes.Buffer
	w := multipart.NewWriter(&b)
	for i, name := range []string{"file", "config", "withdrawal"} {
		p, err := w.CreateFormFile(name, name)
		check(s.t, err)
		_, err = p.Write([][]byte{file, config, withdrawal}[i])
		check(s.t, err)
	}
	check(s.t, w.Close())
	s.updateHTTP("POST", "/api/v1/admin/updates/upload", bearer, w.FormDataContentType(), &b, status)
}

// TestUpdateLifecycle ensures signed withdrawals survive cleanup and override targeting.
func TestUpdateLifecycle(t *testing.T) {
	file := []byte("release package")
	config, withdrawal := testSigner(t)(file, 12, 0)
	s := setup(t)
	admin := token(s.login("admin"))
	account := s.login("tester")
	s.request("GET", updateAdmin, token(account), nil, 403)
	id := uuid.NewString()
	path := "/api/config?channel=release&version=11&baseId=base&installId=" + id
	expect := func(bearer string, envelope []byte) {
		t.Helper()
		data := s.updateHTTP("GET", path, bearer, "", nil, 200)
		var expected []byte
		if envelope != nil {
			expected = protowire.AppendBytes([]byte{10}, envelope)
		}
		if !bytes.Equal(data, expected) {
			t.Fatalf("wrong config, %d bytes want %d", len(data), len(expected))
		}
	}
	expect("", nil)
	draft := s.request("POST", updateAdmin+"/token", admin, nil, 200)["token"].(string)
	s.request("GET", updateAdmin, draft, nil, 401)
	s.uploadUpdate("", file, config, withdrawal, 401)
	s.uploadUpdate(token(account), file, config, withdrawal, 403)
	s.uploadUpdate(draft, file, bytes.Replace(config, []byte("base"), []byte("bose"), 1), withdrawal, 400)
	s.uploadUpdate(draft, []byte("wrong"), config, withdrawal, 400)
	s.uploadUpdate(draft, file, config, config, 400)
	s.uploadUpdate(draft, file, config, withdrawal, 200)
	s.request("DELETE", updateAdmin+"/token", admin, nil, 200)
	s.uploadUpdate(draft, file, config, withdrawal, 401)
	expect("", nil)
	url := fmt.Sprintf("/api/updates/files/%x", sha256.Sum256(file))
	s.updateHTTP("GET", url, "", "", nil, 404)
	action := func(name string, body obj, status int) {
		t.Helper()
		s.request("POST", updateAdmin+"/1/"+name, admin, body, status)
	}
	action("publish", obj{"percent": 101}, 400)
	action("publish", obj{"percent": 0, "devices": []string{"invalid"}}, 400)
	action("publish", obj{"percent": 0, "accounts": []string{account["user"].(map[string]any)["id"].(string)}}, 200)
	expect("", nil)
	expect("expired", nil)
	expect(token(account), config)
	action("publish", obj{"percent": 0, "devices": []string{id}}, 200)
	expect("", config)
	action("cleanup", nil, 409)
	action("pause", nil, 200)
	expect("", nil)
	if string(s.updateHTTP("GET", url, "", "", nil, 206)) != "ele" {
		t.Fatal("wrong Range payload")
	}
	action("cleanup", nil, 409)
	action("withdraw", nil, 200)
	expect("", withdrawal)
	action("publish", obj{"percent": 100}, 409)
	action("cleanup", nil, 200)
	expect("", withdrawal)
	s.updateHTTP("GET", url, "", "", nil, 404)
	s.uploadUpdate(admin, file, config, withdrawal, 409)
	if value := s.request("GET", updateAdmin, admin, nil, 200)["storageBytes"]; value != float64(0) {
		t.Fatal("retained file")
	}
}

// TestUpdatePatch ensures cumulative patches match only the intended base and channel.
func TestUpdatePatch(t *testing.T) {
	file := []byte("patch")
	config, withdrawal := testSigner(t)(file, 5, 3)
	s := setup(t)
	admin := token(s.login("admin"))
	s.uploadUpdate(admin, file, config, withdrawal, 200)
	device := uuid.NewString()
	s.request("POST", updateAdmin+"/1/publish", admin, obj{"percent": 0, "devices": []string{device}}, 200)
	for params, want := range map[string]bool{"release&version=5&baseId=base": true, "release&version=5&baseId=other": false, "release&version=4&baseId=base": false, "debug&version=5&baseId=base": false} {
		raw := s.updateHTTP("GET", "/api/config?installId="+device+"&channel="+params, "", "", nil, 200)
		if (len(raw) > 0) != want {
			t.Fatal(params)
		}
	}
	event := func(version int, name, reason string, status int) {
		b, err := json.Marshal(obj{"channel": "release", "installId": device, "version": version, "patchVersion": 1, "targetVersion": 5, "targetPatch": 3, "event": name, "reason": reason})
		check(t, err)
		s.updateHTTP("POST", "/api/updates/events", "", "application/json", bytes.NewReader(b), status)
	}
	event(4, "check", "", 200)
	event(5, "check", "", 200)
	event(5, "load_failed", "private data", 400)
	event(5, "load_failed", "signature", 200)
	state := s.request("GET", updateAdmin, admin, nil, 200)
	devices := state["distribution"].([]any)
	item := state["items"].([]any)[0].(map[string]any)
	if len(devices) != 1 || devices[0].(map[string]any)["version"] != float64(5) || item["lastFailure"] != "load_failed:signature" || item["events"].(map[string]any)["load_failed"] != float64(1) {
		t.Fatal("wrong distribution or failures")
	}
}

// TestUpdateRequiresPin blocks even correctly signed drafts when the channel has no trust anchor.
func TestUpdateRequiresPin(t *testing.T) {
	file := []byte("patch")
	config, withdrawal := testSigner(t)(file, 5, 3)
	t.Setenv("LOOMI_RELEASE_CERT_SHA256", "")
	s := setup(t)
	s.uploadUpdate(token(s.login("admin")), file, config, withdrawal, 503)
}

// TestUpdateTombstones prevents old cumulative patches from being reissued and
// lets a device already running a withdrawn full release remove its patches.
func TestUpdateTombstones(t *testing.T) {
	sign := testSigner(t)
	s := setup(t)
	admin := token(s.login("admin"))
	file := []byte("shared artifact")
	device := uuid.NewString()
	path := "/api/config?channel=release&version=42&baseId=base&installId=" + device
	trial := obj{"percent": 0, "devices": []string{device}}
	var active, withdrawn [][]byte
	for i := range 4 {
		a, w := sign(file, 42, uint64(i))
		active = append(active, a)
		withdrawn = append(withdrawn, w)
		s.uploadUpdate(admin, file, a, w, 200)
		s.request("POST", fmt.Sprintf("%s/%d/publish", updateAdmin, i+1), admin, trial, 200)
	}
	change := func(id int, action string) {
		t.Helper()
		s.request("POST", fmt.Sprintf("%s/%d/%s", updateAdmin, id, action), admin, nil, 200)
	}
	expect := func(items ...[]byte) {
		t.Helper()
		raw := s.updateHTTP("GET", path, "", "", nil, 200)
		var want []byte
		for _, v := range items {
			want = protowire.AppendBytes(append(want, 10), v)
		}
		if !bytes.Equal(raw, want) {
			t.Fatalf("incorrect response length %d, expected %d", len(raw), len(want))
		}
	}
	expect(active[3])
	change(3, "withdraw")
	change(3, "cleanup")
	expect(active[3], withdrawn[2])
	s.updateHTTP("GET", fmt.Sprintf("/api/updates/files/%x", sha256.Sum256(file)), "", "", nil, 206)
	if s.request("GET", updateAdmin, admin, nil, 200)["storageBytes"] != float64(len(file)) {
		t.Fatal("duplicate storage accounting")
	}
	change(4, "withdraw")
	expect(withdrawn[3], withdrawn[2])
	original := path
	path += "&runningPatch=1&stagedPatch=0"
	expect(withdrawn[3])
	path = original + "&runningPatch=2&stagedPatch=0"
	expect(withdrawn[3], withdrawn[2])
	path = original
	a, w := sign(file, 42, 4)
	s.uploadUpdate(admin, file, a, w, 200)
	s.request("POST", updateAdmin+"/5/publish", admin, trial, 200)
	expect(a, withdrawn[3], withdrawn[2])
	change(1, "withdraw")
	expect(withdrawn[0], withdrawn[3], withdrawn[2])
}

// TestUpdateVersionBounds rejects releases that the platform cannot install.
func TestUpdateVersionBounds(t *testing.T) {
	sign := testSigner(t)
	s := setup(t)
	admin := token(s.login("admin"))
	file := []byte("overflow")
	a, w := sign(file, 1<<31, 0)
	s.uploadUpdate(admin, file, a, w, 400)
}

// TestPatchSafety checks the real upload, scope, duplicate feedback, manual
// recovery, and config filtering contracts through a local HTTP server.
func TestPatchSafety(t *testing.T) {
	sign := testSigner(t)
	file := []byte("signed patch")
	a, w := sign(file, 5, 2)
	s := setup(t)
	admin := token(s.login("admin"))
	unchecked := []byte("unchecked")
	c, x := sign(unchecked, 5, 1)
	s.uploadUpdate(admin, unchecked, c, x, 400)
	s.uploadUpdate(admin, file, a, w, 200)
	first, second := uuid.NewString(), uuid.NewString()
	publish := func(body obj, status int) {
		t.Helper()
		s.request("POST", updateAdmin+"/1/publish", admin, body, status)
	}
	publish(obj{"percent": 100}, 409)
	trial := obj{"percent": 0, "devices": []string{first}}
	publish(trial, 200)
	config := func(id string, want bool) {
		t.Helper()
		raw := s.updateHTTP("GET", "/api/config?channel=release&version=5&baseId=base&installId="+id, "", "", nil, 200)
		if (len(raw) > 0) != want {
			t.Fatalf("config present %t", len(raw) > 0)
		}
	}
	report := func(id string, v int, patch int, event, reason string) {
		t.Helper()
		b, err := json.Marshal(obj{"channel": "release", "installId": id, "version": v, "targetVersion": 5, "targetPatch": patch, "event": event, "reason": reason})
		check(t, err)
		s.updateHTTP("POST", "/api/updates/events", "", "application/json", bytes.NewReader(b), 200)
	}
	config(first, true)
	config(second, false)
	report(second, 5, 2, "merge_failed", "merge")
	report(first, 4, 2, "merge_failed", "merge")
	report(first, 5, 2, "download_failed", "network")
	report(first, 5, 2, "rollback", "withdrawn")
	config(first, true)
	report(first, 5, 2, "merge_failed", "merge")
	config(first, false)
	publish(trial, 409)
	trial["resume"] = true
	publish(trial, 200)
	report(first, 5, 2, "merge_failed", "storage")
	config(first, true)
	publish(obj{"percent": 100}, 409)
	publish(obj{"percent": 100, "expand": true}, 200)
	config(second, true)
	report(second, 5, 2, "merge", "")
	report(second, 5, 2, "merge", "")
	report(first, 5, 2, "rollback", "load")
	config(second, false)
	publish(obj{"percent": 100, "resume": true}, 200)
	report(first, 5, 2, "rollback", "load")
	config(second, true)
	report(second, 5, 2, "install_failed", "installer")
	config(second, false)
	item := s.request("GET", updateAdmin, admin, nil, 200)["items"].([]any)[0].(map[string]any)
	if item["status"] != "paused" || item["failedDevices"] != float64(2) || item["reportingDevices"] != float64(2) || item["rollbackDevices"] != float64(1) {
		t.Fatal("wrong device counts")
	}
}

// TestPatchAccountDelivery verifies delayed reports for account exceptions
// after their scope has narrowed. APK and other patch identities stay active.
func TestPatchAccountDelivery(t *testing.T) {
	sign := testSigner(t)
	s := setup(t)
	admin := token(s.login("admin"))
	account := s.login("tester")
	scope := obj{"percent": 0, "devices": []string{uuid.NewString()}}
	for patch := range 3 {
		file := []byte(fmt.Sprintf("file-%d", patch))
		active, withdrawn := sign(file, 5, uint64(patch))
		s.uploadUpdate(admin, file, active, withdrawn, 200)
		s.request("POST", fmt.Sprintf("%s/%d/publish", updateAdmin, patch+1), admin, scope, 200)
	}
	path := updateAdmin + "/3/publish"
	s.request("POST", path, admin, obj{"percent": 0, "accounts": []string{account["user"].(map[string]any)["id"].(string)}, "expand": true}, 200)
	id := uuid.NewString()
	checkURL := "/api/config?channel=release&version=5&baseId=base&installId=" + id
	if len(s.updateHTTP("GET", checkURL, token(account), "", nil, 200)) == 0 {
		t.Fatal("account exception ignored")
	}
	s.request("POST", path, admin, obj{"percent": 0}, 200)
	report := func(event, reason string, v, patch int) {
		t.Helper()
		b, err := json.Marshal(obj{"channel": "release", "installId": id, "version": v, "patchVersion": 1, "targetVersion": 5, "targetPatch": patch, "event": event, "reason": reason})
		check(t, err)
		s.updateHTTP("POST", "/api/updates/events", "", "application/json", bytes.NewReader(b), 200)
	}
	report("install_failed", "installer", 4, 0)
	report("load_failed", "load", 5, 2)
	items := s.request("GET", updateAdmin, admin, nil, 200)["items"].([]any)
	for i, want := range []string{"paused", "published", "published"} {
		if items[i].(map[string]any)["status"] != want {
			t.Fatalf("release %d expected %s", 3-i, want)
		}
	}
	s.request("POST", path, admin, obj{"percent": 0, "resume": true}, 200)
	report("rollback", "load", 5, 2)
	s.request("POST", updateAdmin+"/3/pause", admin, nil, 200)
	s.request("POST", updateAdmin+"/3/withdraw", admin, nil, 200)
	report("merge_failed", "merge", 5, 2)
	s.request("POST", path, admin, obj{"percent": 0, "resume": true}, 409)
}
