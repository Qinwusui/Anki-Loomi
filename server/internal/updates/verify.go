package updates

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"math"
	"os"
	"slices"
	"strings"

	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/updatepb"
	"google.golang.org/protobuf/proto"
)

// Pins is a process-start snapshot of deployment trust roots by channel.
type Pins map[string]string

// ErrUnconfigured means the deployment has deliberately disabled a channel.
var ErrUnconfigured = errors.New("update signing certificate not configured")

// LoadPins disables missing or malformed channel pins. Environment files are
// supplied by Compose; neither the console nor upload credentials can set them.
func LoadPins() Pins {
	pins := Pins{}
	for _, channel := range []string{"release", "debug"} {
		raw := os.Getenv("LOOMI_" + strings.ToUpper(channel) + "_CERT_SHA256")
		value := strings.ReplaceAll(strings.TrimSpace(raw), ":", "")
		if b, err := hex.DecodeString(value); err == nil && len(b) == sha256.Size {
			pins[channel] = hex.EncodeToString(b)
		}
	}
	return pins
}

// verify authenticates exact bytes before using any client-selected metadata.
func verify(raw []byte, pins Pins) (*updatepb.Release, string, error) {
	var envelope updatepb.Envelope
	if proto.Unmarshal(raw, &envelope) != nil || len(envelope.ProtoReflect().GetUnknown()) != 0 {
		return nil, "", store.Bad
	}
	var r updatepb.Release
	if proto.Unmarshal(envelope.Payload, &r) != nil || len(r.ProtoReflect().GetUnknown()) != 0 || r.Channel != "release" && r.Channel != "debug" {
		return nil, "", store.Bad
	}
	pin := pins[r.Channel]
	if pin == "" {
		return nil, "", ErrUnconfigured
	}
	certHash := sha256.Sum256(envelope.Certificate)
	if hex.EncodeToString(certHash[:]) != pin {
		return nil, "", store.Bad
	}
	cert, err := x509.ParseCertificate(envelope.Certificate)
	if err != nil {
		return nil, "", store.Bad
	}
	digest := sha256.Sum256(envelope.Payload)
	valid := false
	switch key := cert.PublicKey.(type) {
	case *rsa.PublicKey:
		valid = rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], envelope.Signature) == nil
	case *ecdsa.PublicKey:
		valid = ecdsa.VerifyASN1(key, digest[:], envelope.Signature)
	}
	if !valid {
		return nil, "", store.Bad
	}
	return &r, pin, nil
}

// Verify binds both pre-signed lifecycle decisions to one immutable artifact.
// A withdrawal must differ only in the signed withdrawn bit.
func Verify(config, withdrawal []byte, pins Pins, channel, digest string, size int64) (Item, error) {
	r, pin, err := verify(config, pins)
	if err != nil {
		return Item{}, err
	}
	w, _, err := verify(withdrawal, pins)
	if err != nil {
		return Item{}, err
	}
	if r.Withdrawn || !w.Withdrawn || (channel != "" && r.Channel != channel) {
		return Item{}, store.Bad
	}
	w.Withdrawn = false
	if !proto.Equal(r, w) || size <= 0 || r.Version <= 0 || r.Version > math.MaxInt32 || r.PatchVersion < 0 || strings.TrimSpace(r.VersionName) == "" || strings.TrimSpace(r.PatchBaseId) == "" || len(r.PatchBaseId) > 256 {
		return Item{}, store.Bad
	}
	pkg := "com.anki.loomi"
	if r.Channel == "debug" {
		pkg += ".debug"
	}
	if r.PackageName != pkg {
		return Item{}, store.Bad
	}
	url := "/api/updates/files/" + digest
	if r.PatchVersion == 0 {
		if r.VerificationSha256 != "" || r.ApkUrl != url || r.ApkSize != size || r.ApkSha256 != digest || r.PatchUrl != "" || r.PatchSize != 0 || r.PatchSha256 != "" || r.PatchMode != "" {
			return Item{}, store.Bad
		}
	} else if !verifiedPatch(r.VerificationSha256) || !slices.Contains([]string{"silent", "prompt", "force"}, r.PatchMode) || r.PatchUrl != url || r.PatchSize != size || r.PatchSha256 != digest || r.ApkUrl != "" || r.ApkSize != 0 || r.ApkSha256 != "" {
		return Item{}, store.Bad
	}
	return Item{Channel: r.Channel, Version: r.Version, VersionName: r.VersionName, PatchVersion: r.PatchVersion, PatchBaseID: r.PatchBaseId, PatchMode: r.PatchMode, Changelog: r.Changelog, Size: size, SHA256: digest, Pin: pin, Config: config, Withdrawal: withdrawal}, nil
}

// verifiedPatch requires a canonical evidence digest covered by both signed
// lifecycle records. Existing publications remain readable without re-signing.
func verifiedPatch(value string) bool {
	digest, err := hex.DecodeString(value)
	return err == nil && len(digest) == sha256.Size && value == hex.EncodeToString(digest)
}
