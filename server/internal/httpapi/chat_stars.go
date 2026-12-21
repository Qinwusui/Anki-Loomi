package httpapi

import (
	"context"
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// chatStars returns the authenticated reader's projection, never broadcast to the room.
func (a *API) chatStars(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(interface {
		ChatStars(context.Context, string, store.ChatStar) (store.Rows, error)
	})
	if !ok {
		return nil, unavailable
	}
	var q store.ChatStar
	if c.Request.Method == http.MethodPost {
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.Message == "" {
			return nil, store.Bad
		}
	} else {
		q.Couple = c.Query("couple")
	}
	rows, err := db.ChatStars(c.Request.Context(), user(c).ID, q)
	if err != nil {
		return nil, err
	}
	return gin.H{"rows": rows}, nil
}

// chatRecalls allows reconnects to catch recalls without replaying chat history.
func (a *API) chatRecalls(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(interface {
		ChatRecalls(context.Context, string, string, int64) (store.Rows, error)
	})
	if !ok {
		return nil, unavailable
	}
	after, err := number(c, "after")
	if err != nil {
		return nil, err
	}
	rows, err := db.ChatRecalls(c.Request.Context(), user(c).ID, c.Query("couple"), after)
	if err != nil {
		return nil, err
	}
	return gin.H{"rows": rows}, nil
}
