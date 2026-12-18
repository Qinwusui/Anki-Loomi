package httpapi

import (
	"net/http"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// scheduled 不通过共享事件流广播草稿。提交之后才清理已取消的附件。
func (a *API) scheduled(c *gin.Context) (any, error) {
	write := c.Request.Method == http.MethodPost
	x, e := body[store.ScheduleChange](c, write)
	if e != nil {
		return nil, e
	}
	ctx := c.Request.Context()
	var paths []string
	var result gin.H
	e = a.Pairs.Within(ctx, user(c).ID, write, func(g store.Group) error {
		var err error
		if write {
			paths, err = g.Scheduled.ChangeSchedule(ctx, *x)
			if err != nil {
				return err
			}
		}
		items, err := g.Scheduled.Schedules(ctx)
		result = gin.H{"couple": g.Pair.ID, "items": items}
		return err
	})
	if e != nil {
		return nil, e
	}
	for _, id := range paths {
		a.removeAttachment(id)
	}
	return result, nil
}

// RemoveArchivedPart 由定时清理任务在事务完成后调用。
func (a *API) RemoveArchivedPart(id string) { a.removeAttachment(id) }
