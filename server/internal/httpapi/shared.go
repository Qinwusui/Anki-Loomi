package httpapi

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"errors"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"strings"
)

func (a *API) shared(v *gin.RouterGroup) {
	v.GET("/couple", route(a.couple))
	v.POST("/focus/duo", route(a.duoFocus))
	v.POST("/lines", route(a.lines))
	v.POST("/quiz", route(a.quiz))
	v.POST("/ldr/moment", route(a.moment))
	v.POST("/ldr/notes", route(a.desk))
	v.POST("/backup/drafts", route(a.backupDrafts))
	v.POST("/ldr/board", route(a.board))
	v.PUT("/couple/meta", route(a.coupleMeta))
	v.PUT("/plaza/space", route(a.plazaSpace))
	for _, path := range []string{"invite", "join", "unbind", "unbind/cancel"} {
		v.POST("/couple/"+path, route(a.couple))
	}
	v.POST("/media/upload", route(a.upload))
	// 限制同时写盘和解码缩略图的请求数量，避免慢上传占用数据库连接。
	uploads := make(chan struct{}, 8)
	v.POST("/chat/media", route(func(c *gin.Context) (any, error) {
		select {
		case uploads <- struct{}{}:
			defer func() { <-uploads }()
			return a.uploadAttachment(c)
		default:
			return nil, limited
		}
	}))
	v.GET("/chat/scheduled", route(a.scheduled))
	v.POST("/chat/scheduled", route(a.scheduled))
	v.POST("/chat/media/send", route(a.sendAttachments))
	v.POST("/chat/media/cancel", route(a.cancelAttachments))
	v.GET("/media/sign/:id", route(a.sign))
	v.GET("/media/download/:id", route(a.download))
	for _, path := range []string{"chat/messages", "plaza/posts", "plaza/posts/:id/reactions", "plaza/albums", "plaza/albums/:id/photos", "plaza/guestbook", "finance/accounts", "finance/assets", "finance/jars", "finance/places", "finance/transactions", "calendar", "habits", "chores", "todos", "anniversaries", "ldr/daily", "ldr/capsules", "ldr/footprints", "ldr/wishes", "ldr/cowatch"} {
		v.GET("/"+path, route(a.data))
		v.POST("/"+path, route(a.data))
	}
	v.PUT("/plaza/posts/:id", route(a.data))
	v.DELETE("/plaza/posts/:id", route(a.data))
	v.DELETE("/plaza/albums/:id", route(a.data))
	v.DELETE("/plaza/albums/:id/photos/:photoId", route(a.data))
	v.PUT("/plaza/guestbook/:id/reply", route(a.data))
	v.DELETE("/plaza/guestbook/:id", route(a.data))
	v.PUT("/ldr/wishes/:id", route(a.data))
	v.DELETE("/ldr/wishes/:id", route(a.data))
	v.PUT("/anniversaries/:id", route(a.data))
	v.DELETE("/anniversaries/:id", route(a.data))
	v.DELETE("/ldr/footprints/:id", route(a.data))
	v.PUT("/finance/accounts/:id", route(a.data))
	v.DELETE("/finance/accounts/:id", route(a.data))
	v.DELETE("/finance/transactions/:id", route(a.data))
	v.PUT("/presence", route(a.data))
	v.GET("/presence/partner", route(a.data))
	v.GET("/presence/me", route(a.data))
	v.GET("/location/share", route(a.locationShare))
	v.PUT("/location/share", route(a.locationShare))
	v.PUT("/location/fix", route(a.locationFix))
	v.GET("/location/meeting", route(a.meeting))
	v.PUT("/location/meeting", route(a.meeting))
	v.GET("/finance/summary", route(a.data))
	v.GET("/chat/reactions", route(a.data))
	for _, path := range []string{"chat/messages/:id/recall", "chat/messages/:id/reactions", "chat/read", "focus/start", "focus/stop", "ldr/nudge"} {
		v.POST("/"+path, route(a.data))
	}
}
func (a *API) couple(c *gin.Context) (any, error) {
	var in struct {
		Code string `json:"invite_code"`
		Date string `json:"love_start_date"`
	}
	action := "get"
	var arg string
	switch c.FullPath() {
	case "/api/v1/couple/invite":
		action = "invite"
		if c.Request.ContentLength > 0 && decode(c, &in) != nil {
			return nil, store.Bad
		}
		arg = in.Date
	case "/api/v1/couple/join":
		action = "join"
		if decode(c, &in) != nil || in.Code == "" {
			return nil, store.Bad
		}
		arg = in.Code
	case "/api/v1/couple/unbind":
		action = "unbind"
	case "/api/v1/couple/unbind/cancel":
		action = "cancel"
	}
	pair, e := a.Pairs.Pair(c.Request.Context(), user(c).ID, action, arg)
	// Only a fresh, authenticated lookup can authorize clearing local history.
	// A generic proxy/NoRoute 404 has no challenge response. Older clients keep the same status.
	if action == "get" {
		c.Header("Cache-Control", "no-store")
		if errors.Is(e, store.Missing) {
			challenge := c.GetHeader("X-Loomi-Pair-Check")
			if id, err := uuid.Parse(challenge); err == nil && id.String() == challenge {
				c.Header("X-Loomi-Unpaired", challenge)
			}
		}
	}
	if e == nil && action == "unbind" {
		a.Hub.RevokeVoice(pair.ID)
		// Every unbind invalidates both screens, even when neither user shared.
		// Uniform delivery reveals nothing about either user's history or grants.
		a.Hub.Publish(pair, "", "cycle.changed", nil)
		a.Hub.Publish(pair, "", "moment.changed", nil)
		// Both consent revisions were invalidated in the same transaction as cooling.
		a.Hub.Publish(pair, pair.A, "presence.location", nil)
		a.Hub.Publish(pair, pair.B, "presence.location", nil)
	}
	if e == nil && pair.PartnerID != "" {
		pair.PartnerOnline = a.Hub.IsOnline(pair.PartnerID)
	}
	if e == nil && pair.Status == "active" {
		// Resolve menu availability with the normal pair refresh, without fetching private drafts.
		available := false
		if policy, ok := a.Pairs.(interface {
			MemoirEnabled(context.Context, string) (bool, error)
		}); ok {
			ctx := c.Request.Context()
			if settings, err := a.Settings.Load(ctx); err == nil {
				key := a.decisionKey(settings)
				if key != "" {
					enabled, err := policy.MemoirEnabled(ctx, store.FinanceAIKeyHash(key))
					available = err == nil && enabled
				}
			}
		}
		return struct {
			store.Pair
			Memoir bool `json:"memoir_available"`
		}{pair, available}, nil
	}
	return pair, e
}

func (a *API) coupleMeta(c *gin.Context) (any, error) {
	var in struct {
		LoveStartDate   string `json:"love_start_date"`
		NextMeetingDate string `json:"next_meeting_date"`
		NextMeetingNote string `json:"next_meeting_note"`
	}
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	uid := user(c).ID
	pair, e := a.Pairs.UpdateMeta(c.Request.Context(), uid, strings.TrimSpace(in.LoveStartDate), strings.TrimSpace(in.NextMeetingDate), strings.TrimSpace(in.NextMeetingNote))
	if e == nil {
		a.Hub.Publish(pair, uid, "couple.meta", pair)
	}
	return pair, e
}

func (a *API) plazaSpace(c *gin.Context) (any, error) {
	var in struct {
		SpaceCoverMediaID string `json:"space_cover_media_id"`
		SpaceBio          string `json:"space_bio"`
	}
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	uid := user(c).ID
	pair, e := a.Pairs.UpdateSpace(c.Request.Context(), uid, strings.TrimSpace(in.SpaceCoverMediaID), strings.TrimSpace(in.SpaceBio))
	if e == nil {
		a.Hub.Publish(pair, uid, "couple.meta", pair)
	}
	return pair, e
}

// body is decoded before the database transaction so slow requests cannot lock the writer.
func body[T any](c *gin.Context, write bool) (*T, error) {
	if !write {
		return nil, nil
	}
	var x T
	if e := decode(c, &x); e != nil {
		return nil, e
	}
	return &x, nil
}
func (a *API) data(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	uid := user(c).ID
	write := c.Request.Method != "GET"
	path := strings.TrimPrefix(c.FullPath(), "/api/v1/")
	var op func(context.Context, store.Group) (any, error)
	var event string
	fresh := true
	purchase := false
	param := c.Param("id")
	switch path {
	case "chat/messages":
		if write {
			m, e := body[store.Message](c, true)
			if e != nil {
				return nil, e
			}
			event = "chat.message"
			op = func(ctx context.Context, g store.Group) (any, error) {
				var row store.Row
				if expected := c.Query("couple_id"); expected != "" && expected != g.Pair.ID {
					return nil, store.Forbidden
				}
				row, fresh, e = g.Chat.Send(ctx, *m)
				return row, e
			}
		} else {
			after, e := number(c, "after_seq")
			if e != nil {
				return nil, e
			}
			op = func(ctx context.Context, g store.Group) (any, error) { return g.Chat.History(ctx, after) }
		}
	case "chat/messages/:id/recall":
		event = "chat.recall"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return gin.H{"id": param}, g.Chat.Recall(ctx, param)
		}
	case "chat/reactions":
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Chat.MessageReactions(ctx) }
	case "chat/messages/:id/reactions":
		var in struct {
			Emoji string `json:"emoji"`
		}
		if decode(c, &in) != nil || strings.TrimSpace(in.Emoji) == "" {
			return nil, store.Bad
		}
		event = "chat.react"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return g.Chat.ToggleMessageReaction(ctx, param, strings.TrimSpace(in.Emoji))
		}
	case "chat/read":
		var in struct {
			Seq int64 `json:"seq"`
		}
		if decode(c, &in) != nil || in.Seq <= 0 {
			return nil, store.Bad
		}
		event = "chat.ack"
		op = func(ctx context.Context, g store.Group) (any, error) { return in, g.Chat.Read(ctx, in.Seq) }
	case "presence":
		x, e := body[store.Presence](c, true)
		if e != nil {
			return nil, e
		}
		event = "presence.status"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Presence(ctx, x) }
	case "presence/partner":
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Presence(ctx, nil) }
	case "presence/me":
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.OwnPresence(ctx) }
	case "ldr/nudge":
		return a.sendNudge(ctx, uid, "", "")
	case "plaza/posts":
		x, e := body[store.Post](c, write)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Posts(ctx, x) }
	case "plaza/posts/:id":
		event = "plaza.event"
		if c.Request.Method == "PUT" {
			x, e := body[store.Post](c, true)
			if e != nil {
				return nil, e
			}
			op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.UpdatePost(ctx, param, x) }
		} else {
			op = func(ctx context.Context, g store.Group) (any, error) {
				return gin.H{"deleted": true, "id": param}, g.Social.DeletePost(ctx, param)
			}
		}
	case "plaza/posts/:id/reactions":
		x, e := body[store.Reaction](c, write)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Reactions(ctx, param, x) }
	case "plaza/albums":
		x, e := body[store.Album](c, write)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Albums(ctx, x) }
	case "plaza/albums/:id":
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return gin.H{"deleted": true, "id": param}, g.Social.DeleteAlbum(ctx, param)
		}
	case "plaza/albums/:id/photos":
		x, e := body[store.AlbumPhoto](c, write)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.AlbumPhotos(ctx, param, x) }
	case "plaza/albums/:id/photos/:photoId":
		photoID := c.Param("photoId")
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return gin.H{"deleted": true, "id": photoID}, g.Social.DeleteAlbumPhoto(ctx, param, photoID)
		}
	case "plaza/guestbook":
		x, e := body[store.Guestbook](c, write)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Guestbook(ctx, x) }
	case "plaza/guestbook/:id/reply":
		x, e := body[store.Guestbook](c, true)
		if e != nil {
			return nil, e
		}
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return g.Social.ReplyGuestbook(ctx, param, x.ReplyContent)
		}
	case "plaza/guestbook/:id":
		event = "plaza.event"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return gin.H{"deleted": true, "id": param}, g.Social.DeleteGuestbook(ctx, param)
		}
	case "finance/places":
		var input *store.PlaceChange
		if write {
			input = new(store.PlaceChange)
			if err := decodeLimit(c, input, 4096); err != nil {
				return nil, err
			}
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Finance.Places(ctx, input)
			fresh = changed
			return result, err
		}
		event = "finance.event"
	case "finance/jars":
		var input *store.JarPatch
		if write {
			input = new(store.JarPatch)
			if err := decodeLimit(c, input, 2<<20); err != nil {
				return nil, err
			}
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Finance.Jars(ctx, input)
			fresh = changed
			return result, err
		}
		event = "finance.event"
	case "calendar":
		input, e := body[store.CalendarChange](c, write)
		if e != nil {
			return nil, e
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Calendar.Calendar(ctx, input)
			fresh = changed
			return result, err
		}
		event = "calendar.changed"
	case "habits":
		input, e := body[store.HabitChange](c, write)
		if e != nil {
			return nil, e
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Habits.Habits(ctx, input)
			fresh = changed
			return result, err
		}
		event = "habits.changed"
	case "chores":
		input, e := body[store.ChoreChange](c, write)
		if e != nil {
			return nil, e
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Chores.Chores(ctx, input)
			fresh = changed
			return result, err
		}
		event = "chores.changed"
	case "todos":
		input, e := body[store.TodoChange](c, write)
		if e != nil {
			return nil, e
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Todos.Todos(ctx, input)
			purchase = len(result.Posted) > 0
			fresh = changed
			return result, err
		}
		event = "todos.changed"
	case "finance/assets":
		var input *store.AssetChange
		if write {
			input = new(store.AssetChange)
			if err := decodeLimit(c, input, 2<<20); err != nil {
				return nil, err
			}
		}
		op = func(ctx context.Context, g store.Group) (any, error) {
			result, changed, err := g.Finance.Assets(ctx, input)
			fresh = changed
			return result, err
		}
		event = "finance.event"
	case "finance/accounts":
		x, e := body[store.Account](c, write)
		if e != nil {
			return nil, e
		}
		event = "finance.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Finance.Accounts(ctx, x) }
	case "finance/accounts/:id":
		if c.Request.Method == "DELETE" {
			event = "finance.event"
			op = func(ctx context.Context, g store.Group) (any, error) {
				return gin.H{"deleted": true, "id": param}, g.Finance.DeleteAccount(ctx, param)
			}
		} else {
			var in struct {
				Name string `json:"name"`
			}
			if e := decode(c, &in); e != nil {
				return nil, e
			}
			event = "finance.event"
			op = func(ctx context.Context, g store.Group) (any, error) {
				return g.Finance.UpdateAccount(ctx, param, strings.TrimSpace(in.Name))
			}
		}
	case "finance/transactions":
		x, e := body[store.Transaction](c, write)
		if e != nil {
			return nil, e
		}
		event = "finance.event"
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Finance.Transactions(ctx, x) }
	case "finance/transactions/:id":
		event = "finance.event"
		op = func(ctx context.Context, g store.Group) (any, error) {
			return gin.H{"deleted": true, "id": param}, g.Finance.DeleteTransaction(ctx, param)
		}
	case "finance/summary":
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Finance.Summary(ctx) }
	case "ldr/wishes/:id":
		if c.Request.Method == "DELETE" {
			op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.DeleteWish(ctx, param) }
		} else {
			var in struct {
				Done bool `json:"done"`
			}
			if e := decode(c, &in); e != nil {
				return nil, e
			}
			op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.UpdateWish(ctx, param, in.Done) }
		}
	case "anniversaries/:id":
		if c.Request.Method == "DELETE" {
			op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.DeleteAnniversary(ctx, param) }
		} else {
			x, e := body[store.Entry](c, true)
			if e != nil {
				return nil, e
			}
			op = func(ctx context.Context, g store.Group) (any, error) {
				return g.Social.UpdateAnniversary(ctx, param, x)
			}
		}
	case "ldr/footprints/:id":
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.DeleteFootprint(ctx, param) }
	default:
		x, e := body[store.Entry](c, write && path != "focus/stop")
		if e != nil {
			return nil, e
		}
		if strings.HasPrefix(path, "focus/") {
			event = "chat.focus"
			if x == nil {
				x = &store.Entry{}
			}
		}
		op = func(ctx context.Context, g store.Group) (any, error) { return g.Social.Entries(ctx, path, x) }
	}
	var result any
	var pair store.Pair
	e := a.Pairs.Within(ctx, uid, write, func(g store.Group) error { pair = g.Pair; var err error; result, err = op(ctx, g); return err })
	if e != nil {
		return nil, e
	}
	if rows, ok := result.(store.Rows); ok && write && len(rows) == 1 && (event == "finance.event" || event == "plaza.event") {
		result = rows[0]
	}
	// Shared records are resolved live. Invalidate previews without broadcasting
	// coordinates, locked answers or content to unrelated listeners.
	if write && event == "" {
		switch path {
		case "anniversaries", "anniversaries/:id", "ldr/daily", "ldr/footprints", "ldr/footprints/:id", "ldr/wishes", "ldr/wishes/:id":
			a.Hub.Publish(pair, uid, "link.changed", nil)
		}
	}
	if write && event != "" && fresh {
		// Only invalidate the ledger. Investment details belong on the authorized read path.
		payload := result
		if path == "calendar" || path == "habits" || path == "chores" || path == "todos" || path == "finance/assets" || path == "finance/jars" || path == "finance/places" {
			payload = nil
		}
		a.Hub.Publish(pair, uid, event, payload)
		if purchase {
			a.Hub.Publish(pair, uid, "finance.event", nil)
		}
	}
	switch path {
	case "presence", "presence/partner", "presence/me":
		return store.ClientPresence(result.(store.Row), locationV2(c)), nil
	}
	return result, nil
}

// sendNudge preserves the original chat message and events for both entry points.
func (a *API) sendNudge(ctx context.Context, uid, expected, requestID string) (any, error) {
	fresh := true
	var nudgeRow store.Row
	var nudgePair store.Pair
	e := a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
		if expected != "" && g.Pair.ID != expected {
			return store.Forbidden
		}
		nudgePair = g.Pair
		var err error
		if expected == "" {
			nudgeRow, err = g.Chat.NudgeMessage(ctx)
			return err
		}
		// Desktop retries use the chat transaction's UUIDv7 reservation and unique client_msg_id.
		// Never acknowledge a different message or resurrect a recall with the same key.
		const text = "[[loomi:nudge]]"
		nudgeRow, fresh, err = g.Chat.Send(ctx, store.Message{ClientMsgID: requestID, MsgType: "text", ContentMD: text})
		if err == nil && !fresh && (nudgeRow["msg_type"] != "text" || nudgeRow["content_md"] != text || nudgeRow["recalled_at"] != nil) {
			return store.Conflict
		}
		return err
	})
	if e != nil {
		return nil, e
	}
	if fresh {
		a.Hub.Publish(nudgePair, uid, "chat.message", nudgeRow)
		a.Hub.Publish(nudgePair, uid, "ldr.nudge", gin.H{"ok": true})
	}
	return gin.H{"ok": true, "id": nudgeRow["id"], "seq": nudgeRow["seq"]}, nil
}
