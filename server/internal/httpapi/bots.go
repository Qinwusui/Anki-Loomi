package httpapi

import (
	"context"
	"errors"
	"hash/fnv"
	"net/http"
	"sync"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// botStore authorizes every operation in the same transaction as its effects.
type botStore interface {
	BotCommand(context.Context, string, string, bot.Request, bot.Generate) (bot.Result, bot.Events, error)
}

// Limit concurrent submissions by actor without keeping a user-indexed map forever.
var botLocks [256]sync.Mutex

// bots never places a proposal, its rewrite, a receipt or a provider prompt on the public hub.
func (a *API) bots(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	db, ok := a.Pairs.(botStore)
	if !ok {
		return nil, unavailable
	}
	ctx := c.Request.Context()
	uid := user(c).ID
	q := bot.Request{Couple: c.Query("couple")}
	if c.Request.Method == http.MethodPost {
		if err := decodeLimit(c, &q, 6<<20); err != nil {
			return nil, err
		}
		// A private command must never dispatch through the public ask code,
		// even when the client is using an incompatible protocol.
		private := c.FullPath() == "/api/v1/chat/bot/private"
		if private && q.Action == "rewrite" {
			q.Action = "revise"
		}
		if q.Action != "confirm" && q.Action != "cancel" && private != q.PrivateAction() {
			return nil, store.Bad
		}
		if err := q.Validate(); err != nil {
			return nil, err
		}
		// Older protocols did not guarantee client-side redaction before upload.
		if len(q.Images) > 0 && c.GetHeader("X-Loomi-AI") != "2" {
			return nil, store.Bad
		}
		bucket := fnv.New32a()
		if _, err := bucket.Write([]byte(uid)); err != nil {
			return nil, err
		}
		lock := &botLocks[bucket.Sum32()%uint32(len(botLocks))]
		if !lock.TryLock() {
			return nil, store.Conflict
		}
		defer lock.Unlock()
	}
	cfg, err := a.Settings.Load(ctx)
	if err != nil {
		return nil, err
	}
	out, events, err := db.BotCommand(ctx, uid, store.FinanceAIKeyHash(a.decisionKey(cfg)), q, a.BotText)
	if errors.Is(err, bot.ErrNoAccount) {
		c.AbortWithStatusJSON(http.StatusUnprocessableEntity, gin.H{"error": bot.ErrNoAccount.Error()})
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	for _, row := range events.Messages {
		a.Hub.Publish(events.Pair, uid, "chat.message", row)
	}
	if events.Finance {
		a.Hub.Publish(events.Pair, uid, "finance.event", nil)
	}
	if events.Decision {
		a.Hub.Publish(events.Pair, uid, "decision.changed", nil)
	}
	return out, nil
}
