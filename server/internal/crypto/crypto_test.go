package crypto

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func TestPasswordAndSettings(t *testing.T) {
	ctx := t.Context()
	p := Opaque()
	hash, e := Password(ctx, p)
	if e != nil || !strings.HasPrefix(hash, "$argon2id$") {
		t.Fatal("hash", e)
	}
	for _, x := range []string{p, p + "x"} {
		ok, e := Verify(ctx, x, hash)
		if e != nil || ok != (x == p) {
			t.Fatal("password mismatch")
		}
	}
	k := []byte(Opaque()[:32])
	data, e := Seal(k, "a", []byte(p))
	if e != nil {
		t.Fatal(e)
	}
	raw, e := Open(k, "a", data)
	if e != nil || string(raw) != p {
		t.Fatal("decrypt", e)
	}
	if _, e = Open(k, "b", data); e == nil {
		t.Fatal("wrong record")
	}
	data[12] ^= 1
	if _, e = Open(k, "a", data); e == nil {
		t.Fatal("tampering accepted")
	}
}
func TestAccessTURNAndMedia(t *testing.T) {
	k := []byte(Opaque())
	now := time.Unix(1700000000, 0)
	a, e := Access(k, "user", "sid", "phone", now)
	if e != nil {
		t.Fatal(e)
	}
	c, e := Parse(k, a, now)
	if e != nil || c.Device != "phone" || c.Subject != "user" || c.Session != "sid" {
		t.Fatal("claims", e)
	}
	if _, e = Parse(k, a, now.Add(15*time.Minute)); e == nil {
		t.Fatal("expired token")
	}
	if _, e = Parse([]byte(Opaque()), a, now); e == nil {
		t.Fatal("wrong key")
	}
	name, cred := TURN(string(k), "user", now)
	m := hmac.New(sha1.New, k)
	m.Write([]byte("1700003600:user"))
	if name != "1700003600:user" || cred != base64.StdEncoding.EncodeToString(m.Sum(nil)) {
		t.Fatal("coturn")
	}
	exp := now.Unix() + 900
	sig := SignMedia(k, "a", "1", exp)
	if !ValidMedia(k, "a", "1", sig, exp, now.Unix()) || ValidMedia(k, "b", "1", sig, exp, now.Unix()) || ValidMedia(k, "a", "2", sig, exp, now.Unix()) || ValidMedia(k, "a", "1", sig, exp, exp) || ValidMedia(k, "a", "1", sig, exp, exp-901) {
		t.Fatal("invalid grant")
	}
}
