// Package ws multiplexes authenticated devices without holding the hub lock during I/O.
package ws

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"encoding/json"
	"errors"
	"github.com/coder/websocket"
	"github.com/coder/websocket/wsjson"
	"log/slog"
	"net/http"
	"sync"
	"time"
)

// Event is a server envelope. The sender and pair always come from storage.
type Event struct {
	Type   string `json:"type"`
	User   string `json:"user_id,omitempty"`
	Couple string `json:"couple_id,omitempty"`
	Data   any    `json:"data,omitempty"`
}
type Identity struct {
	User, Device, Session string
	Expiry                time.Time
	Pat                   bool // Only negotiated sockets can receive live pat events.
	LocationV2            bool // Negotiated once at the authenticated WebSocket upgrade.
}
type key struct{ user, device string }
type peer struct {
	Identity
	out    chan Event
	kick   chan struct{}
	cancel context.CancelFunc
	voice  *voiceGrant
}
type Hub struct {
	mu      sync.Mutex
	devices map[key]map[*peer]bool
	auth    store.Auth
	pairs   store.Couples
	closed  bool
	wg      sync.WaitGroup
}

func New(auth store.Auth, pairs store.Couples) *Hub {
	return &Hub{devices: make(map[key]map[*peer]bool), auth: auth, pairs: pairs}
}
func (h *Hub) IsOnline(uid string) bool {
	if uid == "" {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for k, set := range h.devices {
		if k.user == uid && len(set) > 0 {
			return true
		}
	}
	return false
}
func (h *Hub) add(p *peer) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		return false
	}
	k := key{p.User, p.Device}
	if h.devices[k] == nil {
		h.devices[k] = map[*peer]bool{}
	}
	h.devices[k][p] = true
	h.armVoice(p)
	h.wg.Add(1)
	return true
}
func (h *Hub) remove(p *peer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	k := key{p.User, p.Device}
	if p.voice != nil {
		p.voice.timer.Stop()
		p.voice.timer = nil
	}
	delete(h.devices[k], p)
	if len(h.devices[k]) == 0 {
		delete(h.devices, k)
	}
	h.wg.Done()
}

// Close cancels hijacked connections which http.Server.Shutdown does not manage.
func (h *Hub) Close() {
	h.mu.Lock()
	h.closed = true
	for _, set := range h.devices {
		for p := range set {
			p.cancel()
		}
	}
	h.mu.Unlock()
	h.wg.Wait()
}
func (h *Hub) Count() int { h.mu.Lock(); defer h.mu.Unlock(); return len(h.devices) }

// Kick can invalidate either a single session or all sessions after reset.
func (h *Hub) Kick(sid, user string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, set := range h.devices {
		for p := range set {
			if p.Session == sid || p.User == user {
				if p.voice != nil {
					p.voice.revoked = true
				}
				select {
				case p.kick <- struct{}{}:
				default:
				}
			}
		}
	}
}
func (p *peer) enqueue(e Event) {
	select {
	case p.out <- e:
	default:
		p.cancel()
	}
}

// Publish isolates delivery by both recipients determined at commit time.
func (h *Hub) Publish(pair store.Pair, from, kind string, data any) {
	// Never queue a coordinate snapshot. The receiver reads the latest authorized projection.
	if kind == "presence.location" || kind == "presence.status" {
		data = nil
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for k, set := range h.devices {
		if k.user == pair.A || k.user == pair.B {
			for p := range set {
				if kind == "moment.changed" && !p.Pat {
					continue
				}
				if kind == "cycle.changed" {
					// This invalidation carries no user, relationship or health data.
					p.enqueue(Event{Type: kind})
					continue
				}
				p.enqueue(Event{kind, from, pair.ID, data})
			}
		}
	}
}

// preparePresence discards obsolete pairs and refreshes disclosure at delivery, including after replay.
func (h *Hub) preparePresence(ctx context.Context, who Identity, ev *Event) error {
	return h.pairs.Within(ctx, who.User, false, func(g store.Group) error {
		if g.Pair.ID != ev.Couple || (ev.User != g.Pair.A && ev.User != g.Pair.B) {
			return store.Forbidden
		}
		if ev.Type == "location.focus" {
			if !who.LocationV2 {
				return store.Forbidden
			}
			if g.Pair.Status != "active" {
				return store.Cooling
			}
			return nil
		}
		var row store.Row
		var err error
		if who.User == ev.User {
			row, err = g.Social.OwnPresence(ctx)
		} else {
			row, err = g.Social.Presence(ctx, nil)
		}
		if err != nil {
			return err
		}
		if !who.LocationV2 {
			// Old clients replace cached partner state only for the original status event.
			ev.Type = "presence.status"
		}
		ev.Data = store.ClientPresence(row, who.LocationV2)
		return nil
	})
}
func write(ctx context.Context, c *websocket.Conn, e Event) error {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return wsjson.Write(ctx, c, e)
}

// validate distinguishes a socket deadline from a revoked login. A normal
// access-token timeout must never erase the device's refresh credentials.
func (h *Hub) validate(ctx context.Context, p *peer) error {
	h.mu.Lock()
	active := p.Expiry.After(time.Now())
	h.mu.Unlock()
	if !active {
		return context.DeadlineExceeded
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	_, err := h.auth.Authenticate(ctx, p.User, p.Session, p.Device)
	return err
}

// Serve registers before replay to close the gap between history and live delivery.
func (h *Hub) Serve(w http.ResponseWriter, r *http.Request, who Identity, last int64) {
	var grant *voiceGrant
	if r.Header.Get("X-Loomi-Voice") == "1" {
		grant = h.negotiateVoice(r.Context(), who.User)
		if grant != nil {
			w.Header().Set("X-Loomi-Voice", grant.id)
		}
	}
	c, e := websocket.Accept(w, r, nil)
	if e != nil {
		return
	}
	defer c.CloseNow()
	c.SetReadLimit(65536)
	var ctx context.Context
	var cancel context.CancelFunc
	if grant == nil {
		ctx, cancel = context.WithDeadline(r.Context(), who.Expiry)
	} else {
		ctx, cancel = context.WithCancel(r.Context())
		grant.done = ctx.Done()
	}
	defer cancel()
	p := &peer{Identity: who, out: make(chan Event, 64), kick: make(chan struct{}, 1), cancel: cancel, voice: grant}
	if !h.add(p) {
		return
	}
	defer h.remove(p)
	if h.validate(ctx, p) != nil {
		return
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer cancel()
		defer func() {
			if recover() != nil {
				slog.Error("socket reader stopped")
			}
		}()
		h.read(ctx, c, p)
	}()
	defer func() { cancel(); <-done }()
	var cid string
	for {
		var page store.Rows
		e = h.pairs.Within(ctx, p.User, false, func(g store.Group) error {
			if grant != nil && (grant.couple != g.Pair.ID || g.Pair.Status != "active") {
				return store.Conflict
			}
			if cid != "" && cid != g.Pair.ID {
				return store.Forbidden
			}
			cid = g.Pair.ID
			var err error
			page, err = g.Chat.History(ctx, last)
			return err
		})
		if errors.Is(e, store.Forbidden) {
			if grant != nil {
				return
			}
			break
		}
		if e != nil {
			return
		}
		for _, row := range page {
			select {
			case <-p.kick:
				writeKick(ctx, c)
				return
			default:
			}
			if e = write(ctx, c, Event{"chat.message", row["sender_id"].(string), cid, row}); e != nil {
				return
			}
			last = row["seq"].(int64)
		}
		if len(page) < 100 {
			break
		}
	}
	t := time.NewTicker(25 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-p.kick:
			writeKick(ctx, c)
			return
		case ev := <-p.out:
			if err := h.validate(ctx, p); err != nil {
				if errors.Is(err, store.Unauthorized) {
					writeKick(ctx, c)
				}
				return
			}
			switch ev.Type {
			case "presence.location", "presence.status", "location.focus":
				if err := h.preparePresence(ctx, who, &ev); err != nil {
					if errors.Is(err, store.Forbidden) || errors.Is(err, store.Cooling) {
						continue
					}
					return
				}
			}
			if ev.Type == "chat.message" && ev.Couple == cid {
				if row, ok := ev.Data.(store.Row); ok && row["seq"].(int64) <= last {
					continue
				}
			}
			if e = write(ctx, c, ev); e != nil {
				return
			}
		case <-t.C:
			if err := h.validate(ctx, p); err != nil {
				if errors.Is(err, store.Unauthorized) {
					writeKick(ctx, c)
				}
				return
			}
			ping, stop := context.WithTimeout(ctx, 8*time.Second)
			e = c.Ping(ping)
			stop()
			if e != nil {
				return
			}
		}
	}
}
func writeKick(ctx context.Context, c *websocket.Conn) {
	if e := write(ctx, c, Event{Type: "session.kick"}); e != nil && ctx.Err() == nil {
		slog.Debug("kick delivery closed")
	}
}
func (h *Hub) read(ctx context.Context, c *websocket.Conn, p *peer) {
	for {
		var in struct {
			Type string          `json:"type"`
			Data json.RawMessage `json:"data"`
		}
		if e := wsjson.Read(ctx, c, &in); e != nil {
			return
		}
		if h.validate(ctx, p) != nil {
			return
		}
		if in.Type == "ping" {
			p.enqueue(Event{Type: "pong"})
			continue
		}
		var pair store.Pair
		var data any
		fresh := true
		e := h.pairs.Within(ctx, p.User, true, func(g store.Group) error {
			pair = g.Pair
			switch in.Type {
			case "chat.message":
				var m store.Message
				if json.Unmarshal(in.Data, &m) != nil {
					return store.Bad
				}
				var err error
				data, fresh, err = g.Chat.Send(ctx, m)
				return err
			case "presence.status":
				var v store.Presence
				if json.Unmarshal(in.Data, &v) != nil {
					return store.Bad
				}
				var err error
				data, err = g.Social.Presence(ctx, &v)
				return err
			case "location.focus":
				if !p.LocationV2 {
					return store.Forbidden
				}
				// Only the two ephemeral flags may cross the pair boundary.
				var focus struct {
					Foreground bool `json:"foreground"`
					Viewing    bool `json:"viewing"`
				}
				if json.Unmarshal(in.Data, &focus) != nil {
					return store.Bad
				}
				focus.Viewing = focus.Foreground && focus.Viewing
				data = focus
				return nil
			case "chat.urgent", "chat.focus", "chat.typing", "ldr.nudge", "watch.sync", "webrtc.signal":
				data = in.Data
				return nil
			default:
				return store.Bad
			}
		})
		if e != nil {
			reason := "invalid_request"
			if errors.Is(e, store.Cooling) {
				reason = "cooling_off"
			} else if errors.Is(e, store.Forbidden) {
				reason = "forbidden"
			}
			p.enqueue(Event{Type: "error", Data: reason})
			continue
		}
		if fresh {
			h.Publish(pair, p.User, in.Type, data)
		}
		if in.Type == "chat.message" {
			p.enqueue(Event{"chat.ack", p.User, pair.ID, data})
		}
	}
}

// PatTargets captures current, capable sockets. A reconnect during commit cannot inherit a tap.
func (h *Hub) PatTargets(uid string) func(Event) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	var targets []*peer
	for k, set := range h.devices {
		if k.user != uid {
			continue
		}
		for p := range set {
			if p.Pat && p.Expiry.After(time.Now()) && (p.voice == nil || !p.voice.revoked) {
				targets = append(targets, p)
			}
		}
	}
	if len(targets) == 0 {
		return nil
	}
	return func(ev Event) bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		submitted := false
		for _, p := range targets {
			if h.closed || !h.devices[key{uid, p.Device}][p] || !p.Expiry.After(time.Now()) || (p.voice != nil && p.voice.revoked) {
				continue
			}
			// A busy connection drops the tap without disrupting ordinary chat.
			select {
			case p.out <- ev:
				submitted = true
			default:
			}
		}
		return submitted
	}
}
