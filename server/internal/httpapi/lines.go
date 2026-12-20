package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// lines broadcasts only a pair-scoped invalidation after commit.
func (a *API) lines(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.LineRequest
	if decodeLimit(c, &q, 4096) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	uid, ctx := user(c).ID, c.Request.Context()
	var pair store.Pair
	var result store.LineBook
	write := q.Action != store.LineRead
	err := a.Pairs.Within(ctx, uid, write, func(g store.Group) error {
		pair = g.Pair
		var e error
		result, e = g.Lines.Play(ctx, q)
		return e
	})
	if err != nil {
		return nil, err
	}
	if write {
		a.Hub.Publish(pair, uid, "lines.changed", nil)
	}
	return result, nil
}
