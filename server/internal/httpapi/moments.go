package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/ws"
	"github.com/gin-gonic/gin"
)

// moment binds every operation, including claiming an ephemeral ticket, to the active pair.
func (a *API) moment(c *gin.Context) (any, error) {
	var q store.MomentRequest
	if decodeLimit(c, &q, 2048) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	ctx, uid := c.Request.Context(), user(c).ID
	var result store.MomentResult
	var pair store.Pair
	var submit func(ws.Event) bool
	err := a.Pairs.Within(ctx, uid, q.Action != store.MomentGet, func(g store.Group) error {
		pair = g.Pair
		if pair.Status != "active" || pair.ID != q.Couple {
			return store.Forbidden
		}
		if q.Action == store.MomentPat {
			submit = a.Hub.PatTargets(pair.PartnerID)
			if submit == nil {
				result = store.MomentResult{Couple: pair.ID, Pat: store.PatUnavailable}
				return nil
			}
		}
		var e error
		result, e = g.Moments.ApplyMoment(ctx, q)
		return e
	})
	if err != nil {
		return nil, err
	}
	switch q.Action {
	case store.MomentPat:
		if result.Pat == store.PatLimited {
			return nil, limited
		}
		if result.Pat == store.PatSubmitted && !submit(ws.Event{Type: "moment.pat", User: uid, Couple: pair.ID, Data: result.Ticket}) {
			result.Pat = store.PatUnavailable
		}
	case store.MomentReceive, store.MomentShare, store.MomentClear:
		// Recipients must authenticate afresh to read a projection. No private text on the socket.
		a.Hub.Publish(pair, "", "moment.changed", nil)
	case store.MomentGet, store.MomentClaim:
	}
	return result, nil
}
