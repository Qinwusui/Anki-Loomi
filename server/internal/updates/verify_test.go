package updates

import (
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"errors"
	"fmt"
	"math/big"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/updatepb"
	"google.golang.org/protobuf/proto"
)

// TestRolloutBuckets locks the stable percentage boundary across server restarts.
func TestRolloutBuckets(t *testing.T) {
	const device = "00000000-0000-4000-8000-000000000001"
	const account = "00000000-0000-4000-8000-000000000002"
	for p := 0; p <= 100; p++ {
		r := Rollout{Percent: p}
		if r.Includes(device, "") != (p >= 49) || r.Includes(account, "") != (p >= 72) {
			t.Fatalf("changed cohort at %d", p)
		}
	}
	r := Rollout{Devices: []string{device}, Accounts: []string{account}}
	if !r.Includes(device, "") || !r.Includes(account, account) || r.Includes(account, "") {
		t.Fatal("incorrect identifier type")
	}
}

// TestDebugRSA binds the channel, content digest and paired decisions, including
// the exact certificate rather than any key presented by the upload client.
func TestDebugRSA(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(2), NotAfter: time.Now().Add(time.Hour)}
	cert, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, key.Public(), key)
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("LOOMI_DEBUG_CERT_SHA256", fmt.Sprintf("%X", sha256.Sum256(cert)))
	t.Setenv("LOOMI_RELEASE_CERT_SHA256", "bad")
	pins := LoadPins()
	if pins["release"] != "" {
		t.Fatal("invalid pin accepted")
	}
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("APK")))
	release := &updatepb.Release{Version: 10, VersionName: "demo", ApkUrl: "/api/updates/files/" + digest, ApkSize: 3, ApkSha256: digest, PatchBaseId: "base", Channel: "debug", PackageName: "com.anki.loomi.debug"}
	sign := func() []byte {
		payload, e := proto.Marshal(release)
		if e != nil {
			t.Fatal(e)
		}
		sum := sha256.Sum256(payload)
		sig, e := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, sum[:])
		if e != nil {
			t.Fatal(e)
		}
		raw, e := proto.Marshal(&updatepb.Envelope{Payload: payload, Signature: sig, Certificate: cert})
		if e != nil {
			t.Fatal(e)
		}
		return raw
	}
	config := sign()
	release.Withdrawn = true
	withdrawal := sign()
	if _, err := Verify(config, withdrawal, pins, "debug", digest, 3); err != nil {
		t.Fatal(err)
	}
	if _, err := Verify(config, withdrawal, pins, "release", digest, 3); !errors.Is(err, store.Bad) {
		t.Fatal("channel mismatch")
	}
	release.Version++
	if _, err := Verify(config, sign(), pins, "debug", digest, 3); !errors.Is(err, store.Bad) {
		t.Fatal("unmatched withdrawal")
	}
	pins["debug"] = strings.Repeat("0", 64)
	if _, err := Verify(config, withdrawal, pins, "debug", digest, 3); !errors.Is(err, store.Bad) {
		t.Fatal("untrusted certificate")
	}
}
