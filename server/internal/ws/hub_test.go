package ws

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"testing"
	"time"
)

func TestDeviceFanoutAndTargetedKick(t *testing.T) {
	h := New(nil, nil)
	add := func(user, device string) *peer {
		_, cancel := context.WithCancel(t.Context())
		t.Cleanup(cancel)
		p := &peer{Identity: Identity{User: user, Device: device, Session: user + "-" + device}, out: make(chan Event, 2), kick: make(chan struct{}, 1), cancel: cancel}
		if !h.add(p) {
			t.Fatal("hub closed")
		}
		t.Cleanup(func() { h.remove(p) })
		return p
	}
	phone, tablet, partner, other := add("a", "phone"), add("a", "tablet"), add("b", "phone"), add("c", "phone")
	if h.Count() != 4 {
		t.Fatal("duplicate device identifiers across users")
	}
	for _, kind := range []string{"chat.message", "chat.focus", "chat.urgent", "presence.status", "presence.location", "location.focus", "ldr.nudge", "watch.sync", "webrtc.signal", "plaza.event", "finance.event"} {
		h.Publish(store.Pair{ID: "ab", A: "a", B: "b"}, "a", kind, store.Row{"latitude": 32})
		for _, p := range []*peer{phone, tablet, partner} {
			select {
			case event := <-p.out:
				if (kind == "presence.location" || kind == "presence.status") && event.Data != nil {
					t.Fatal("queued stale coordinates")
				}
				if event.Couple != "ab" || event.Type != kind {
					t.Fatal("wrong event")
				}
			default:
				t.Fatal("missing event")
			}
		}
		if len(other.out) != 0 {
			t.Fatal("event crossed couples")
		}
	}
	h.Kick("a-phone", "")
	if len(phone.kick) != 1 || len(tablet.kick)+len(partner.kick)+len(other.kick) != 0 {
		t.Fatal("kick scope")
	}
}

// TestPatTargetsNeverTransfer checks a reconnect with the same device and session during commit.
func TestPatTargetsNeverTransfer(t *testing.T) {
	h := New(nil, nil)
	add := func() *peer {
		_, cancel := context.WithCancel(t.Context())
		t.Cleanup(cancel)
		p := &peer{Identity: Identity{User: "u", Device: "d", Session: "s", Expiry: time.Now().Add(time.Minute), Pat: true}, out: make(chan Event, 1), cancel: cancel}
		if !h.add(p) {
			t.Fatal("closed")
		}
		return p
	}
	old := add()
	send := h.PatTargets("u")
	h.remove(old)
	current := add()
	defer h.remove(current)
	if send == nil || send(Event{Type: "moment.pat"}) || len(current.out) != 0 || len(old.out) != 0 {
		t.Fatal("reconnected peer inherited ticket")
	}
	current.out <- Event{Type: "chat.message"}
	if h.PatTargets("u")(Event{Type: "moment.pat"}) || (<-current.out).Type != "chat.message" {
		t.Fatal("crowded queue replaced chat")
	}
}
