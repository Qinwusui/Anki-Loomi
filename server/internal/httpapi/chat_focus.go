package httpapi

import (
	"context"
	"errors"
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// chatFocus returns only authenticated account projections. It never pushes a chat alert.
func (a *API) chatFocus(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(interface {
		ChatFocus(context.Context, string, store.FocusRequest) (store.FocusView, error)
	})
	if !ok {
		return nil, unavailable
	}
	var q store.FocusRequest
	if c.Request.Method == http.MethodPost {
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.Action == "" {
			return nil, store.Bad
		}
	} else {
		q.Couple = c.Query("couple")
	}
	view, err := db.ChatFocus(c.Request.Context(), user(c).ID, q)
	if errors.Is(err, store.ErrFocusLimit) {
		return nil, limited
	}
	return view, err
}
