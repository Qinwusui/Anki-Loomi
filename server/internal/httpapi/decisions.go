package httpapi

import (
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/decision"
	"com.anki.loomi/server/internal/store"
	"context"
	"github.com/gin-gonic/gin"
	"hash/fnv"
	"net/http"
)

// DecisionStore keeps the current pair, encrypted preference data and chat invitations atomic.
type DecisionStore interface {
	Decisions(context.Context, string, string) (decision.Result, error)
	ChangeDecision(context.Context, string, decision.Request, decision.Judge) (store.Pair, store.Row, error)
}

func (a *API) decisionKey(s config.Settings) string {
	if s.DecisionKey != "" {
		return s.DecisionKey
	}
	return a.Config.GeminiKey
}

// demoDecision runs the same rule engine in memory without touching a real account or provider.
func demoDecision(c *gin.Context) (any, error) {
	var r decision.Round
	ctx := c.Request.Context()
	_, err := r.Apply(ctx, 0, decision.Request{Action: "create", Title: "晚餐", Options: []string{"椰子鸡", "烤肉", "火锅"}}, "demo", 0, nil)
	if err != nil {
		return nil, err
	}
	for i, v := range [][]int{{2, 3, 1}, {3, 1, 0}} {
		_, err = r.Apply(ctx, i, decision.Request{Action: "submit", ID: r.ID, Version: r.Version, Vote: decision.Vote{Ratings: v}}, "", 0, nil)
		if err != nil {
			return nil, err
		}
	}
	return gin.H{"label": r.Options[r.Choice], "score": r.Ranking[0].Score}, nil
}

// Test the saved key with synthetic data only, even when real evaluation is disabled.
func (a *API) testDecision(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	s, e := a.Settings.Load(ctx)
	if e != nil {
		return nil, e
	}
	key := a.decisionKey(s)
	if key == "" {
		return nil, store.Bad
	}
	_, e = (decision.Gemini{Key: key}).Evaluate(ctx, "选一种颜色", []string{"蓝色", "红色"}, [2]string{"喜欢冷色", ""})
	if e != nil {
		return nil, unavailable
	}
	return gin.H{"ok": true}, nil
}
func (a *API) decisions(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	ctx := c.Request.Context()
	uid := user(c).ID
	db, ok := a.Pairs.(DecisionStore)
	if !ok {
		return nil, unavailable
	}
	settings, e := a.Settings.Load(ctx)
	if e != nil {
		return nil, e
	}
	key := a.decisionKey(settings)
	enabled := settings.DecisionEnabled && key != ""
	cid := c.Query("couple")
	if c.Request.Method == http.MethodPost {
		var q decision.Request
		if err := decode(c, &q); err != nil {
			return nil, err
		}
		cid = q.Couple
		// Concurrent submissions cannot dispatch duplicate provider requests for the same pair.
		bucket := fnv.New32a()
		if _, e = bucket.Write([]byte(cid)); e != nil {
			return nil, e
		}
		mu := &a.decisionLocks[bucket.Sum32()%uint32(len(a.decisionLocks))]
		if !mu.TryLock() {
			return nil, store.Conflict
		}
		defer mu.Unlock()
		var judge decision.Judge
		if enabled {
			judge = decision.Gemini{Key: key}
		} else {
			q.Vote.Consent = false
		}
		pair, row, err := db.ChangeDecision(ctx, uid, q, judge)
		if err != nil {
			return nil, err
		}
		if row != nil {
			a.Hub.Publish(pair, uid, "chat.message", row)
		}
		a.Hub.Publish(pair, uid, "decision.changed", nil)
	}
	out, e := db.Decisions(ctx, uid, cid)
	out.Available = enabled
	return out, e
}
