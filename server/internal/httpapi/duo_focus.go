package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// duoFocus invalidates authenticated projections. Legacy clocks receive only active timers.
func (a *API) duoFocus(c *gin.Context) (any, error) {
	var q store.DuoRequest
	if decodeLimit(c, &q, 2048) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	uid, ctx := user(c).ID, c.Request.Context()
	var state store.DuoState
	var pair store.Pair
	err := a.Pairs.Within(ctx, uid, q.Action != store.DuoRead, func(g store.Group) error {
		pair = g.Pair
		var e error
		state, e = g.Duo.Focus(ctx, q)
		return e
	})
	if err != nil {
		return nil, err
	}
	switch q.Action {
	case store.DuoAccept, store.DuoStop, store.DuoStart:
		a.Hub.Publish(pair, uid, "chat.focus", state.Active)
	case store.DuoMark:
		a.Hub.Publish(pair, uid, "habits.changed", nil)
	case store.DuoLocal, store.DuoRead:
		// Private reservations are only observed on the caller's next authenticated read.
	case store.DuoContinue, store.DuoInvite, store.DuoDecline, store.DuoCancel:
		a.Hub.Publish(pair, uid, "duo.changed", nil)
	}
	return state, nil
}
