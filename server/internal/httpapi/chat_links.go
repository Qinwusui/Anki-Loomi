package httpapi

import (
	"context"
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// chatLinks keeps private, pending and withdrawn sources out of the attachment queue.
func (a *API) chatLinks(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(interface {
		ChatLinks(context.Context, string, store.ChatLink) (store.Rows, error)
	})
	if !ok {
		return nil, unavailable
	}
	var q store.ChatLink
	if c.Request.Method == http.MethodPost {
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.ID == "" || q.Request == "" {
			return nil, store.Bad
		}
	} else {
		off, err := number(c, "offset")
		if err != nil {
			return nil, err
		}
		q = store.ChatLink{Couple: c.Query("couple"), Source: c.Query("source"), ID: c.Query("id"), Offset: off}
	}
	rows, err := db.ChatLinks(c.Request.Context(), user(c).ID, q)
	if err != nil {
		return nil, err
	}
	return gin.H{"rows": rows}, nil
}
