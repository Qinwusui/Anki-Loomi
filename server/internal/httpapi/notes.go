package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// desk uses a separate route so an older server can never ignore the pair guard on a nudge.
func (a *API) desk(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.DeskRequest
	if decodeLimit(c, &q, 32<<10) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	ctx, uid := c.Request.Context(), user(c).ID
	if q.Action == store.DeskNudge {
		return a.sendNudge(ctx, uid, q.Couple, q.ID)
	}
	var result store.DeskResult
	var pair store.Pair
	write := q.Action != store.DeskList && q.Action != store.DeskRotate
	err := a.Pairs.Within(ctx, uid, write, func(g store.Group) error {
		if g.Pair.Status != "active" || g.Pair.ID != q.Couple {
			return store.Forbidden
		}
		pair = g.Pair
		var e error
		result, e = g.Desk.Notes(ctx, q)
		return e
	})
	if err == nil && write {
		a.Hub.Publish(pair, "", "desk.changed", nil)
	}
	return result, err
}
