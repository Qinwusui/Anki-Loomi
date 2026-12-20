package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

// backupDrafts checks publication history without uploading any draft body or changing state.
func (a *API) backupDrafts(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.DraftQuery
	if decodeLimit(c, &q, 16<<10) != nil || q.Couple == "" || len(q.IDs) == 0 || len(q.IDs) > 256 {
		return nil, store.Bad
	}
	seen := make(map[string]bool, len(q.IDs))
	for _, id := range q.IDs {
		parsed, err := uuid.Parse(id)
		if err != nil || parsed.String() != id || seen[id] {
			return nil, store.Bad
		}
		seen[id] = true
	}
	ctx, uid := c.Request.Context(), user(c).ID
	out := store.DraftProof{Couple: q.Couple, Viewer: uid, Kind: q.Kind}
	err := a.Pairs.Within(ctx, uid, false, func(g store.Group) error {
		if g.Pair.Status != "active" || g.Pair.ID != q.Couple {
			return store.Forbidden
		}
		var e error
		out.Unused, e = g.Drafts.UnusedDrafts(ctx, q.Kind, q.IDs)
		return e
	})
	return out, err
}
