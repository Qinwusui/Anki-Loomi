package httpapi

import (
	"context"
	"fmt"
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// financeAIAdminStore limits the console to approval and per-user mode changes.
type financeAIAdminStore interface {
	FinanceAIAdmin(context.Context, string) (store.FinanceAIAdmin, error)
	ApproveFinanceAI(context.Context, string) error
	SetFinanceAITest(context.Context, string, bool) error
}

// financeAIAdmin requires explicit confirmation for the active paid Gemini
// project on every enable. Disabling never requires a working credential.
func (a *API) financeAIAdmin(c *gin.Context) (any, error) {
	db, ok := a.Settings.(financeAIAdminStore)
	if !ok {
		return nil, unavailable
	}
	ctx := c.Request.Context()
	var in struct {
		Enabled       *bool `json:"enabled"`
		PaidConfirmed bool  `json:"paid_confirmed"`
	}
	if c.Request.Method == http.MethodPut {
		if err := decode(c, &in); err != nil || in.Enabled == nil {
			return nil, store.Bad
		}
		if !*in.Enabled {
			return gin.H{"enabled": false}, db.ApproveFinanceAI(ctx, "")
		}
		if !in.PaidConfirmed {
			return nil, store.Bad
		}
	}
	// Serialize key selection with provider saves in this process.
	a.settingsMu.Lock()
	defer a.settingsMu.Unlock()
	settings, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, fmt.Errorf("load finance AI settings: %w", err)
	}
	hash := store.FinanceAIKeyHash(a.decisionKey(settings))
	if c.Request.Method == http.MethodGet {
		return db.FinanceAIAdmin(ctx, hash)
	}
	if hash == "" {
		return nil, store.Bad
	}
	return gin.H{"enabled": true}, db.ApproveFinanceAI(ctx, hash)
}

// financeAITestAccount accepts an explicit mode only for the selected user ID.
func (a *API) financeAITestAccount(c *gin.Context) (any, error) {
	db, ok := a.Settings.(financeAIAdminStore)
	if !ok {
		return nil, unavailable
	}
	var in struct {
		TestMode *bool `json:"test_mode"`
	}
	if err := decode(c, &in); err != nil || in.TestMode == nil {
		return nil, store.Bad
	}
	err := db.SetFinanceAITest(c.Request.Context(), c.Param("id"), *in.TestMode)
	return gin.H{"test_mode": *in.TestMode}, err
}
