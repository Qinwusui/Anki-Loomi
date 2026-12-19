package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
	"net/http"
)

// meeting sends a payload-free invalidation after commit. No coordinates enter the socket queue.
func (a *API) meeting(c *gin.Context) (any, error) {
	ctx, uid := c.Request.Context(), user(c).ID
	write := c.Request.Method == http.MethodPut
	var q store.MeetingRequest
	if write {
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.Action == "" {
			return nil, store.Bad
		}
	}
	var r store.MeetingState
	var p store.Pair
	err := a.Pairs.Within(ctx, uid, write, func(g store.Group) error {
		p = g.Pair
		var e error
		r, e = g.Location.Meeting(ctx, q)
		return e
	})
	if err == nil && write {
		a.Hub.Publish(p, uid, "meeting.changed", nil)
	}
	c.Header("Cache-Control", "no-store")
	return r, err
}
