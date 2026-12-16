package httpapi

import (
	"context"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// CycleStore binds all operations to the authenticated user. A nonempty
// returned pair identifies recipients of a content-free refresh signal.
type CycleStore interface {
	Cycle(context.Context, string) (store.CycleBook, error)
	SaveCycle(context.Context, string, int64, store.CycleData) (store.CycleBook, store.Pair, error)
	ShareCycle(context.Context, string, string, int64, bool) (store.CycleBook, store.Pair, error)
	PartnerCycle(context.Context, string) (store.PartnerCycle, error)
}

// cycle fetches the current private snapshot.
func (a *API) cycle(c *gin.Context) (any, error) {
	return a.Cycles.Cycle(c.Request.Context(), user(c).ID)
}

// partnerCycle never accepts a target user from the request.
func (a *API) partnerCycle(c *gin.Context) (any, error) {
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
	return a.notifyCycle(a.Cycles.SaveCycle(c.Request.Context(), uid, *in.Revision, data))
}

// shareCycle accepts explicit consent for the expected relationship only.
func (a *API) shareCycle(c *gin.Context) (any, error) {
	var in struct {
		OwnerID  string `json:"owner_id"`
		CoupleID string `json:"couple_id"`
		Revision *int64 `json:"revision"`
		Enabled  *bool  `json:"enabled"`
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
	return a.notifyCycle(a.Cycles.ShareCycle(c.Request.Context(), uid, in.CoupleID, *in.Revision, *in.Enabled))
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
