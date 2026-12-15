// Package crypto owns token formats and key separation for Loomi.
package crypto

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"github.com/golang-jwt/jwt/v5"
	"golang.org/x/crypto/argon2"
	"math/big"
	"strconv"
	"strings"
	"time"
)

const (
	AccessTTL  = 15 * time.Minute
	RefreshTTL = 30 * 24 * time.Hour
)

var b64 = base64.RawURLEncoding

// Serialize memory-hard work inside the 192 MiB container.
var slot = make(chan struct{}, 1)

func derive(ctx context.Context, password string, salt []byte) ([]byte, error) {
	select {
	case slot <- struct{}{}:
		defer func() { <-slot }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	return argon2.IDKey([]byte(password), salt, 2, 24*1024, 1, 32), ctx.Err()
}

const prefix = "$argon2id$v=19$m=24576,t=2,p=1$"

// Password hashes a password with a fresh 128-bit salt.
func Password(ctx context.Context, p string) (string, error) {
	salt := make([]byte, 16)
	rand.Read(salt)
	key, e := derive(ctx, p, salt)
	if e != nil {
		return "", e
	}
	return prefix + b64.EncodeToString(salt) + "$" + b64.EncodeToString(key), nil
}

// Verify only accepts the fixed cost profile written above.
func Verify(ctx context.Context, p, hash string) (bool, error) {
	s, k, ok := strings.Cut(strings.TrimPrefix(hash, prefix), "$")
	salt, e := b64.DecodeString(s)
	if !strings.HasPrefix(hash, prefix) || !ok || e != nil || len(salt) != 16 {
		return false, nil
	}
	key, e := derive(ctx, p, salt)
	return hmac.Equal([]byte(b64.EncodeToString(key)), []byte(k)), e
}

// Seal binds the encrypted settings to their storage key.
func Seal(key []byte, name string, plain []byte) ([]byte, error) {
	a, e := gcm(key)
	if e != nil {
		return nil, e
	}
	return a.Seal(nil, nil, plain, []byte(name)), nil
}
func gcm(key []byte) (cipher.AEAD, error) {
	if len(key) != 32 {
		return nil, errors.New("invalid master key")
	}
	b, e := aes.NewCipher(key)
	if e != nil {
		return nil, e
	}
	return cipher.NewGCMWithRandomNonce(b)
}

// Open authenticates before returning plaintext.
func Open(key []byte, name string, data []byte) ([]byte, error) {
	a, e := gcm(key)
	if e != nil {
		return nil, e
	}
	return a.Open(nil, nil, data, []byte(name))
}

// Claims identifies one device session. Roles are always fetched from storage.
type Claims struct {
	Session string `json:"sid"`
	Device  string `json:"device_id"`
	jwt.RegisteredClaims
}

// Access issues a short-lived access token.
func Access(key []byte, uid, sid, device string, now time.Time) (string, error) {
	return jwt.NewWithClaims(jwt.SigningMethodHS256, Claims{sid, device, jwt.RegisteredClaims{Subject: uid, Issuer: "loomi", IssuedAt: jwt.NewNumericDate(now), ExpiresAt: jwt.NewNumericDate(now.Add(AccessTTL))}}).SignedString(key)
}

// Parse validates issuer, lifetime and algorithm.
func Parse(key []byte, token string, now time.Time) (Claims, error) {
	var c Claims
	_, e := jwt.ParseWithClaims(token, &c, func(*jwt.Token) (any, error) { return key, nil }, jwt.WithValidMethods([]string{"HS256"}), jwt.WithIssuer("loomi"), jwt.WithExpirationRequired(), jwt.WithTimeFunc(func() time.Time { return now }))
	return c, e
}

// Opaque generates a random refresh token or invitation.
func Opaque() string { b := make([]byte, 32); rand.Read(b); return b64.EncodeToString(b) }

// Code returns a uniform six-digit verification code.
func Code() (string, error) {
	n, e := rand.Int(rand.Reader, big.NewInt(1000000))
	if e != nil {
		return "", e
	}
	return fmt.Sprintf("%06d", n), nil
}

// Digest separates HMAC domains by purpose.
func Digest(key []byte, purpose, text string) string {
	m := hmac.New(sha256.New, key)
	m.Write([]byte(purpose + "\x00" + text))
	return b64.EncodeToString(m.Sum(nil))
}

// TURN uses Coturn's REST authentication format.
func TURN(secret, user string, now time.Time) (string, string) {
	name := strconv.FormatInt(now.Add(time.Hour).Unix(), 10) + ":" + user
	m := hmac.New(sha1.New, []byte(secret))
	m.Write([]byte(name))
	return name, base64.StdEncoding.EncodeToString(m.Sum(nil))
}

// SignMedia authenticates the couple, asset and absolute expiry.
func SignMedia(key []byte, couple, id string, exp int64) string {
	return Digest(key, "media", fmt.Sprintf("%s/%s/%d", couple, id, exp))
}

// ValidMedia rejects expired and excessively long grants.
func ValidMedia(key []byte, couple, id, sig string, exp, now int64) bool {
	return exp > now && exp <= now+900 && hmac.Equal([]byte(sig), []byte(SignMedia(key, couple, id, exp)))
}
