package httpapi

import (
	"context"
	"net/http"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// analysisStore handles membership, consent, task recovery and authorized history together.
type analysisStore interface {
	Analysis(context.Context, string, string, analysis.Request, analysis.Generator) (analysis.State, error)
}

// billAnalysis never accepts credentials, quota flags or raw ledger data from the device.
func (a *API) billAnalysis(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(analysisStore)
	if !ok {
		return nil, unavailable
	}
	var q analysis.Request
	if c.Request.Method == http.MethodPost {
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		if q.Action == "" {
			return nil, store.Bad
		}
	}
	ctx := c.Request.Context()
	settings, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, err
	}
	key := a.decisionKey(settings)
	return db.Analysis(ctx, user(c).ID, store.FinanceAIKeyHash(key), q, insights.Gemini{Key: key})
}
