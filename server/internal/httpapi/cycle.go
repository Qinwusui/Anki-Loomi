package httpapi

import (
	"context"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// CycleStore binds all operations to the authenticated user. A nonempty
// returned pair identifies recipients of a content-free refresh signal.
type CycleStore interface {
	cycleChatStore
	Cycle(context.Context, string) (store.CycleBook, error)
	SaveCycleData(context.Context, string, int64, store.CycleData, bool) (store.CycleBook, store.Pair, error)
	ShareCycle(context.Context, string, string, int64, bool) (store.CycleBook, store.Pair, error)
	ShareCycleScope(context.Context, string, string, int64, store.CycleScope, bool) (store.CycleBook, store.Pair, error)
	PreviewCycle(context.Context, string, string, int64, store.CycleScope) (store.SharedCycle, error)
	PartnerCycle(context.Context, string) (store.PartnerCycle, error)
	SharedCycle(context.Context, string) (store.SharedCycle, error)
}

// cycleVersion rejects ambiguous negotiation instead of silently falling
// back to a full-history legacy grant during a scoped write.
func cycleVersion(c *gin.Context) {
	values := c.Request.Header.Values("X-Loomi-Cycle")
	if len(values) > 1 || (len(values) == 1 && values[0] != "2" && values[0] != "1") {
		fail(c, store.Bad)
	}
}

// cycleV2 selects the response contract, never the user's authorization.
func cycleV2(c *gin.Context) bool { return c.GetHeader("X-Loomi-Cycle") == "2" }

// ownerCycle maps the encrypted legacy format to the exact original choices.
func ownerCycle(c *gin.Context, book store.CycleBook) store.CycleBook {
	if cycleV2(c) {
		book.Scope = book.EffectiveScope()
	} else {
		book.Scope = nil
	}
	return book
}

// cycle fetches the current private snapshot.
func (a *API) cycle(c *gin.Context) (any, error) {
	book, err := a.Cycles.Cycle(c.Request.Context(), user(c).ID)
	return ownerCycle(c, book), err
}

// partnerCycle never accepts a target user from the request.
func (a *API) partnerCycle(c *gin.Context) (any, error) {
	if cycleV2(c) {
		return a.Cycles.SharedCycle(c.Request.Context(), user(c).ID)
	}
	return a.Cycles.PartnerCycle(c.Request.Context(), user(c).ID)
}

// saveCycle requires explicit lists, paused flag and revision, including zero
// and empty values. Missing fields cannot silently clear the owner's history.
func (a *API) saveCycle(c *gin.Context) (any, error) {
	var in struct {
		OwnerID  string              `json:"owner_id"`
		Revision *int64              `json:"revision"`
		Periods  []store.CyclePeriod `json:"periods"`
		Days     []store.CycleDay    `json:"days"`
		Paused   *bool               `json:"paused"`
	}
	if err := decodeLimit(c, &in, 4<<20); err != nil {
		return nil, err
	}
	if in.OwnerID == "" || in.Revision == nil || *in.Revision < 0 || in.Periods == nil || in.Days == nil || in.Paused == nil {
		return nil, store.Bad
	}
	uid := user(c).ID
	if uid != in.OwnerID {
		return nil, store.Forbidden
	}
	data := store.CycleData{Periods: in.Periods, Days: in.Days, Paused: *in.Paused}
	book, p, err := a.Cycles.SaveCycleData(c.Request.Context(), uid, *in.Revision, data, cycleV2(c))
	return a.notifyCycle(ownerCycle(c, book), p, err)
}

// previewCycle accepts the same request as enable but cannot mutate consent.
func (a *API) previewCycle(c *gin.Context) (any, error) {
	return a.cycleConsent(c, true)
}

// shareCycle accepts explicit consent for the expected relationship only.
func (a *API) shareCycle(c *gin.Context) (any, error) {
	return a.cycleConsent(c, false)
}

// cycleConsent requires explicit start and offset even when empty or zero.
func (a *API) cycleConsent(c *gin.Context, preview bool) (any, error) {
	var in struct {
		OwnerID        string `json:"owner_id"`
		CoupleID       string `json:"couple_id"`
		Revision       *int64 `json:"revision"`
		Enabled        *bool  `json:"enabled"`
		NotesConfirmed bool   `json:"notes_confirmed"`
		Scope          *struct {
			Fields        []store.CycleField `json:"fields"`
			History       store.CycleHistory `json:"history"`
			Start         *string            `json:"start"`
			OffsetMinutes *int               `json:"offset_minutes"`
		} `json:"scope"`
	}
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	if in.OwnerID == "" || in.CoupleID == "" || in.Revision == nil || *in.Revision < 0 || in.Enabled == nil {
		return nil, store.Bad
	}
	uid := user(c).ID
	if uid != in.OwnerID {
		return nil, store.Forbidden
	}
	ctx := c.Request.Context()
	if !cycleV2(c) || !*in.Enabled {
		if preview || in.Scope != nil || in.NotesConfirmed {
			return nil, store.Bad
		}
		return a.notifyCycle(a.Cycles.ShareCycle(ctx, uid, in.CoupleID, *in.Revision, *in.Enabled))
	}
	if in.Scope == nil || in.Scope.Start == nil || in.Scope.OffsetMinutes == nil {
		return nil, store.Bad
	}
	scope := store.CycleScope{Fields: in.Scope.Fields, History: in.Scope.History, Start: *in.Scope.Start, OffsetMinutes: *in.Scope.OffsetMinutes}
	if preview {
		return a.Cycles.PreviewCycle(ctx, uid, in.CoupleID, *in.Revision, scope)
	}
	return a.notifyCycle(a.Cycles.ShareCycleScope(ctx, uid, in.CoupleID, *in.Revision, scope, in.NotesConfirmed))
}

// notifyCycle publishes only after successful commit. Recipients must reauthorize via GET.
func (a *API) notifyCycle(book store.CycleBook, p store.Pair, err error) (any, error) {
	if err != nil {
		return nil, err
	}
	if p.ID != "" {
		a.Hub.Publish(p, "", "cycle.changed", nil)
	}
	return book, nil
}
