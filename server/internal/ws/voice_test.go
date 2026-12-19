package ws

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"errors"
	"sync"
	"testing"
	"time"
)

// TestVoiceRenewalConcurrent exercises token changes, an idempotent lost
// receipt, identity isolation, and revocation while other operations run.
func TestVoiceRenewalConcurrent(t *testing.T) {
	h := New(nil, nil)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	who := Identity{User: "a", Device: "device", Session: "login", Expiry: time.Now().Add(time.Minute), Pat: true}
	p := &peer{Identity: who, voice: &voiceGrant{id: "conn", couple: "pair", done: ctx.Done()}, cancel: cancel, kick: make(chan struct{}, 1)}
	if !h.add(p) {
		t.Fatal("registration")
	}
	defer h.remove(p)
	next := who
	next.Expiry = who.Expiry.Add(time.Minute)
	for _, change := range []func(*Identity){
		func(v *Identity) { v.User = "other" },
		func(v *Identity) { v.Session = "other" },
		func(v *Identity) { v.Device = "other" },
	} {
		other := next
		change(&other)
		if h.RenewVoice(other, "pair", "conn") {
			t.Fatal("different owner extended a lease")
		}
	}
	if !h.RenewVoice(next, "pair", "conn") {
		t.Fatal("initial renewal failed")
	}
	if !h.RenewVoice(next, "pair", "conn") {
		t.Fatal("retrying a lost acknowledgement must not drop a still-valid call")
	}
	if h.RenewVoice(who, "pair", "conn") {
		t.Fatal("stale lease accepted")
	}
	var workers sync.WaitGroup
	for i := 1; i <= 24; i++ {
		workers.Go(func() {
			token := next
			token.Expiry = next.Expiry.Add(time.Duration(i) * time.Second)
			h.RenewVoice(token, "pair", "conn")
			h.PatTargets("a")
		})
	}
	workers.Wait()
	if !p.Expiry.Equal(next.Expiry.Add(24 * time.Second)) {
		t.Fatal("concurrent renewal regressed expiry")
	}
	next.Expiry = next.Expiry.Add(time.Minute)
	h.Kick("login", "")
	if h.RenewVoice(next, "pair", "conn") || h.PatTargets("a") != nil {
		t.Fatal("kick did not revoke access")
	}
}

// revokedAuth models an actual revocation distinct from a socket deadline.
type revokedAuth struct{ store.Auth }

func (revokedAuth) Authenticate(context.Context, string, string, string) (store.User, error) {
	return store.User{}, store.Unauthorized
}

// TestVoiceExpiryNeverKicks covers the gap before the cancellation timer runs.
func TestVoiceExpiryNeverKicks(t *testing.T) {
	h := New(revokedAuth{}, nil)
	for _, grant := range []*voiceGrant{nil, {}} {
		p := &peer{Identity: Identity{Expiry: time.Now().Add(-time.Second)}, voice: grant}
		if !errors.Is(h.validate(t.Context(), p), context.DeadlineExceeded) {
			t.Fatal("access expiry should only close the socket")
		}
		p.Expiry = time.Now().Add(time.Minute)
		if !errors.Is(h.validate(t.Context(), p), store.Unauthorized) {
			t.Fatal("revoked session was not kicked")
		}
	}
}
