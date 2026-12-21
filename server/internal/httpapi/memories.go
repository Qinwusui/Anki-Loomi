package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// memories returns no cacheable material. Invalidation events never contain private text.
func (a *API) memories(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.MemoryRequest
	if decodeLimit(c, &q, 4096) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	ctx := c.Request.Context()
	var pair store.Pair
	var page store.MemoryPage
	write := q.Action != store.MemoryList && q.Action != store.MemoryVerify
	err := a.Pairs.Within(ctx, user(c).ID, write, func(g store.Group) error {
		pair = g.Pair
		var e error
		page, e = g.Memories.Apply(ctx, q)
		return e
	})
	if err == nil && write {
		a.Hub.Publish(pair, "", "memories.changed", nil)
	}
	return page, err
}
