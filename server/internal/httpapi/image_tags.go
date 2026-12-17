package httpapi

import (
	"context"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// imageTagStore only accepts approved labels attached to an already delivered message.
type imageTagStore interface {
	SaveImageTags(context.Context, string, string, string, []string) error
}

// saveChatImageTags never receives an attachment, OCR text, or a caller-supplied author.
func (a *API) saveChatImageTags(c *gin.Context) (any, error) {
	var q struct {
		Couple string   `json:"couple_id"`
		Client string   `json:"client_msg_id"`
		Tags   []string `json:"tags"`
	}
	if err := decodeLimit(c, &q, 1024); err != nil {
		return nil, err
	}
	db, ok := a.Pairs.(imageTagStore)
	if !ok {
		return nil, unavailable
	}
	if q.Couple == "" || q.Client == "" {
		return nil, store.Bad
	}
	if err := db.SaveImageTags(c.Request.Context(), user(c).ID, q.Couple, q.Client, q.Tags); err != nil {
		return nil, err
	}
	return gin.H{"ok": true}, nil
}
