package httpapi

import (
	"context"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// cycleChatStore 把在线预览、发送、查看都绑定到已认证的用户。
type cycleChatStore interface {
	PreviewCycleCard(context.Context, string, store.CycleCardSelection) (store.PendingCycleCard, error)
	SendCycleCard(context.Context, string, store.CycleCardSend) (store.Row, store.Pair, error)
	CycleCards(context.Context, string, string, []string) (store.CycleCardBatch, error)
}

// cardSelectionRequest 区分缺失字段与统计所需的空日期、UTC 零偏移。
type cardSelectionRequest struct {
	CoupleID      string             `json:"couple_id"`
	OwnerID       string             `json:"owner_id"`
	Date          *string            `json:"date"`
	Fields        []store.CycleField `json:"fields"`
	OffsetMinutes *int               `json:"offset_minutes"`
}

// selection 仅映射已声明的字段，所有显示值由服务端计算。
func (r cardSelectionRequest) selection() (store.CycleCardSelection, error) {
	if r.Date == nil || r.OffsetMinutes == nil {
		return store.CycleCardSelection{}, store.Bad
	}
	return store.CycleCardSelection{
		CoupleID: r.CoupleID, OwnerID: r.OwnerID, Date: *r.Date, Fields: r.Fields, OffsetMinutes: *r.OffsetMinutes,
	}, nil
}

// previewCycleCard 在只读预览时不发送聊天或日历事件。
func (a *API) previewCycleCard(c *gin.Context) (any, error) {
	var in cardSelectionRequest
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	selection, err := in.selection()
	if err != nil {
		return nil, err
	}
	return a.Cycles.PreviewCycleCard(c.Request.Context(), user(c).ID, selection)
}

// sendCycleCard 只向 WebSocket 发布已经提交且不含日历详情的普通消息。
func (a *API) sendCycleCard(c *gin.Context) (any, error) {
	var in struct {
		Selection   cardSelectionRequest `json:"selection"`
		Token       string               `json:"token"`
		ClientMsgID string               `json:"client_msg_id"`
		ContentMD   string               `json:"content_md"`
	}
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	selection, err := in.Selection.selection()
	if err != nil || in.Token == "" {
		return nil, store.Bad
	}
	uid := user(c).ID
	row, p, err := a.Cycles.SendCycleCard(c.Request.Context(), uid, store.CycleCardSend{
		Selection: selection, Token: in.Token, ClientMsgID: in.ClientMsgID, ContentMD: in.ContentMD,
	})
	if err != nil {
		return nil, err
	}
	if p.ID != "" {
		a.Hub.Publish(p, uid, "chat.message", row)
	}
	return row, nil
}

// cycleCards 每次仅查询当前可见的消息 ID。未授权、已撤回的项不出现在响应中。
func (a *API) cycleCards(c *gin.Context) (any, error) {
	var in struct {
		CoupleID string   `json:"couple_id"`
		IDs      []string `json:"ids"`
	}
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	return a.Cycles.CycleCards(c.Request.Context(), user(c).ID, in.CoupleID, in.IDs)
}
