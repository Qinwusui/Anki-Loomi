package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// board publishes invalidation only. Clients fetch ordered history with a guarded cursor.
func (a *API) board(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.BoardRequest
	if decodeLimit(c, &q, 32<<10) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	ctx := c.Request.Context()
	var pair store.Pair
	var result store.BoardPage
	err := a.Pairs.Within(ctx, user(c).ID, q.Op != nil, func(g store.Group) error {
		pair = g.Pair
		var e error
		result, e = g.Boards.Apply(ctx, q)
		return e
	})
	if err == nil && q.Op != nil {
		a.Hub.Publish(pair, "", "board.changed", nil)
	}
	return result, err
}
