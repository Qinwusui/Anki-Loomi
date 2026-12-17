package httpapi

import (
	"context"
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// relationshipJobs reads only an active pair and never takes an owner from the client.
type relationshipJobs interface {
	BotProfiles(context.Context, string, string) ([]store.BotProfile, error)
	EditBotProfile(context.Context, string, string, string, string) error
	BotWeekly(context.Context, string, string) ([]store.BotReport, error)
	RunBotJobs(context.Context, func(context.Context, string, []string) (string, error)) error
}

// RunBotJobs is invoked by the server's maintenance worker, under its cancellation scope.
func (a *API) RunBotJobs(ctx context.Context) error {
	db, ok := a.Pairs.(relationshipJobs)
	if !ok {
		return unavailable
	}
	return db.RunBotJobs(ctx, a.BotText)
}

// botProfiles updates one of the viewer's own entries, then reloads both current profiles.
func (a *API) botProfiles(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(relationshipJobs)
	if !ok {
		return nil, unavailable
	}
	ctx, uid, cid := c.Request.Context(), user(c).ID, c.Query("couple")
	if c.Request.Method == http.MethodPost {
		var q struct {
			Couple string  `json:"couple"`
			ID     string  `json:"id"`
			Text   *string `json:"text"`
		}
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.Text == nil {
			return nil, store.Bad
		}
		cid = q.Couple
		if err := db.EditBotProfile(ctx, uid, cid, q.ID, *q.Text); err != nil {
			return nil, err
		}
	}
	rows, err := db.BotProfiles(ctx, uid, cid)
	return gin.H{"rows": rows}, err
}

// botWeekly is a read-only command. Opening history never regenerates a report.
func (a *API) botWeekly(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(relationshipJobs)
	if !ok {
		return nil, unavailable
	}
	rows, err := db.BotWeekly(c.Request.Context(), user(c).ID, c.Query("couple"))
	return gin.H{"rows": rows}, err
}
