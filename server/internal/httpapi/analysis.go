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
	// A private action must never be interpreted as a legacy, auto-publishing request.
	if (q.Action == "private_preview" || q.Action == "private_confirm" || q.Action == "share") && c.GetHeader("X-Loomi-AI") != "2" {
		return nil, store.Bad
	}
	// Legacy clients describe personal analysis as private. Require a client that displays the new result audience.
	if (q.Action == "preview" || q.Action == "confirm") && c.GetHeader("X-Loomi-AI") != "2" {
		return analysis.State{Reports: []analysis.Report{}, Message: "请升级恋屿后再生成，正式 AI 结果将自动发送至两人聊天"}, nil
	}
	ctx := c.Request.Context()
	settings, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, err
	}
	key := a.decisionKey(settings)
	return db.Analysis(ctx, user(c).ID, store.FinanceAIKeyHash(key), q, insights.Gemini{Key: key})
}
