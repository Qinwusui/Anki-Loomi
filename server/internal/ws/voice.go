package ws

import (
	"context"
	"time"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// voiceGrant is specific to a single upgraded socket. The hub mutex protects
// its deadline, revocation and timer. No credentials are sent through the hub.
type voiceGrant struct {
	id, couple string
	timer      *time.Timer
	revoked    bool
	done       <-chan struct{}
}

// negotiateVoice only enables renewal for an already active pair.
func (h *Hub) negotiateVoice(ctx context.Context, user string) *voiceGrant {
	var pair string
	if err := h.pairs.Within(ctx, user, true, func(g store.Group) error {
		if g.Pair.Status != "active" {
			return store.Forbidden
		}
		pair = g.Pair.ID
		return nil
	}); err != nil || pair == "" {
		return nil
	}
	return &voiceGrant{id: uuid.NewString(), couple: pair}
}

// armVoice starts with the original JWT deadline. A timer already queued
// before Reset must recheck the current expiry under the same lock.
func (h *Hub) armVoice(p *peer) {
	if p.voice == nil {
		return
	}
	p.voice.timer = time.AfterFunc(time.Until(p.Expiry), func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		if p.voice.timer != nil && !p.Expiry.After(time.Now()) {
			p.voice.revoked = true
			p.cancel()
		}
	})
}

// RenewVoice requires a fresh HTTP authentication and a current pair grant.
// No socket can be revived after expiry, cancellation, kick or separation.
func (h *Hub) RenewVoice(who Identity, pair, connection string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		return false
	}
	for p := range h.devices[key{who.User, who.Device}] {
		v := p.voice
		if v == nil || v.revoked || p.Session != who.Session || v.id != connection || v.couple != pair {
			continue
		}
		select {
		case <-v.done:
			return false
		default:
		}
		if !p.Expiry.After(time.Now()) || who.Expiry.Before(p.Expiry) {
			return false
		}
		// A duplicate after a lost HTTP response cannot extend the deadline.
		if who.Expiry.Equal(p.Expiry) {
			return true
		}
		p.Expiry = who.Expiry
		v.timer.Reset(time.Until(who.Expiry))
		return true
	}
	return false
}

// RevokeVoice closes only negotiated sockets of the separated pair.
func (h *Hub) RevokeVoice(pair string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, set := range h.devices {
		for p := range set {
			if p.voice != nil && p.voice.couple == pair {
				p.voice.revoked = true
				p.cancel()
			}
		}
	}
}
