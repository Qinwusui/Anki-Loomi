package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// quiz sends no prompts, answers or receipts in events, errors or notifications.
func (a *API) quiz(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "no-store")
	var q store.QuizRequest
	if decodeLimit(c, &q, 4096) != nil || q.Couple == "" {
		return nil, store.Bad
	}
	uid, ctx := user(c).ID, c.Request.Context()
	var pair store.Pair
	var result store.QuizBook
	write := q.Action != store.QuizRead
	err := a.Pairs.Within(ctx, uid, write, func(g store.Group) error {
		pair = g.Pair
		var e error
		result, e = g.Quizzes.Play(ctx, q)
		return e
	})
	if err != nil {
		return nil, err
	}
	if write {
		a.Hub.Publish(pair, uid, "quiz.changed", nil)
	}
	return result, nil
}
