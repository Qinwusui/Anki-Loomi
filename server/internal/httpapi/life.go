package httpapi

import (
	"context"
	"net/http"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// lifeStore authorizes preview sources and atomically applies confirmed transactions.
type lifeStore interface {
	Life(context.Context, string, string, life.Request, life.Generator, life.PhotoLoader) (life.State, error)
	LifeEntries(context.Context, string, string, []store.Transaction) (store.Pair, error)
}

// lifePolicyStore exposes aggregate counters only, without drafts or credentials.
type lifePolicyStore interface {
	LifeSettings(context.Context, string, *life.Policy) (life.Settings, error)
}

// lifeAI obtains the model and paid-project fingerprint exclusively from server settings.
func (a *API) lifeAI(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(lifeStore)
	if !ok {
		return nil, unavailable
	}
	var q life.Request
	if c.Request.Method == http.MethodPost {
		// Four MiB of JPEGs expand under base64. Leave room for the validated text and IDs.
		if err := decodeLimit(c, &q, 6<<20); err != nil || q.Action == "" {
			return nil, store.Bad
		}
	}
	// Legacy clients describe generated content as private and may still send
	// original images. Do not generate or broadcast on their behalf.
	if (q.Action == "preview" || q.Action == "confirm" || q.Action == "consent") && c.GetHeader("X-Loomi-AI") != "2" {
		return life.State{Features: []life.FeatureState{}, Drafts: []life.Draft{}, Sources: []life.Source{}, Message: "请升级恋屿后再生成，正式 AI 结果将自动发送至两人聊天"}, nil
	}
	if q.OnDay != nil {
		q.Session = c.MustGet("claims").(crypto.Claims).Session
	}
	ctx := c.Request.Context()
	settings, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, err
	}
	key := a.decisionKey(settings)
	return db.Life(ctx, user(c).ID, store.FinanceAIKeyHash(key), q, life.Gemini{Key: key}, a.lifePhoto)
}

// lifeEntries broadcasts a content-free invalidation only after the batch commits.
func (a *API) lifeEntries(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(lifeStore)
	if !ok {
		return nil, unavailable
	}
	var in struct {
		ID      string              `json:"id"`
		Entries []store.Transaction `json:"entries"`
	}
	if err := decode(c, &in); err != nil || in.ID == "" || len(in.Entries) == 0 {
		return nil, store.Bad
	}
	uid := user(c).ID
	pair, err := db.LifeEntries(c.Request.Context(), uid, in.ID, in.Entries)
	if err != nil {
		return nil, err
	}
	a.Hub.Publish(pair, uid, "finance.event", nil)
	return gin.H{"ok": true}, nil
}

// lifeAdmin requires explicit values to avoid silently disabling a rule on partial updates.
func (a *API) lifeAdmin(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Settings.(lifePolicyStore)
	if !ok {
		return nil, unavailable
	}
	var policy *life.Policy
	if c.Request.Method == http.MethodPut {
		var in struct {
			Feature life.Feature `json:"feature"`
			Enabled *bool        `json:"enabled"`
		}
		if err := decode(c, &in); err != nil || in.Feature == "" || in.Enabled == nil {
			return nil, store.Bad
		}
		policy = &life.Policy{Feature: in.Feature, Enabled: *in.Enabled}
	}
	ctx := c.Request.Context()
	settings, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, err
	}
	return db.LifeSettings(ctx, store.FinanceAIKeyHash(a.decisionKey(settings)), policy)
}
