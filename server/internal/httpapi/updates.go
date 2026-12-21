package httpapi

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/updates"
	"github.com/gin-gonic/gin"
)

// updateStore limits the console and public routes to their own storage API.
type updateStore interface {
	SetUploadToken(context.Context, string) error
	CheckUploadToken(context.Context, string) error
	SaveDraft(context.Context, updates.Item, string, string) (int64, error)
	ChangeRelease(context.Context, int64, string, updates.Rollout, updates.Pins, string) error
	DownloadAllowed(context.Context, string, updates.Pins) error
	UpdateConfig(context.Context, updates.Query) ([]byte, error)
	ReportUpdate(context.Context, updates.Event) error
	UpdateDashboard(context.Context) (updates.Dashboard, error)
}

// updateRoutes snapshots pins once and never mounts scoped credentials on the
// administrative group. Only a validated draft upload accepts those credentials.
type updateRoutes struct {
	api  *API
	db   updateStore
	pins updates.Pins
	dir  string
}

// mountUpdates uses the existing administrative role middleware for all changes.
func (a *API) mountUpdates(r *gin.Engine, admin *gin.RouterGroup) {
	db, ok := a.Settings.(updateStore)
	if !ok {
		return
	}
	u := updateRoutes{api: a, db: db, pins: updates.LoadPins(), dir: filepath.Join(a.Config.DataDir, "updates")}
	r.GET("/api/config", route(u.config))
	r.GET("/api/updates/files/:digest", route(u.file))
	r.HEAD("/api/updates/files/:digest", route(u.file))
	r.POST("/api/updates/events", route(u.event))
	r.POST("/api/v1/admin/updates/upload", route(u.upload))
	admin.GET("/updates", route(u.dashboard))
	admin.POST("/updates/token", route(u.token))
	admin.DELETE("/updates/token", route(u.token))
	admin.POST("/updates/:id/:action", route(u.change))
}

// config treats an expired login as anonymous so public emergency notices still arrive.
func (u updateRoutes) config(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	version, err := number(c, "version")
	channel := c.Query("channel")
	q := updates.Query{Channel: channel, Pin: u.pins[channel], Device: c.Query("installId"), BaseID: c.Query("baseId"), Version: version}
	if err != nil || version <= 0 || channel != "debug" && channel != "release" || !updates.ValidID(q.Device) || len(q.BaseID) > 256 {
		return nil, store.Bad
	}
	if c.Query("runningPatch") != "" && c.Query("stagedPatch") != "" {
		q.Compact = true
		if q.RunningPatch, err = number(c, "runningPatch"); err != nil {
			return nil, err
		}
		if q.StagedPatch, err = number(c, "stagedPatch"); err != nil {
			return nil, err
		}
	}
	c.Header("Cache-Control", "private, no-store")
	if token, ok := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer "); ok {
		claims, e := crypto.Parse(u.api.Config.JWT, token, time.Now())
		if e == nil {
			account, e := u.api.Auth.Authenticate(ctx, claims.Subject, claims.Session, claims.Device)
			if e == nil {
				q.Account = account.ID
			} else if ctx.Err() != nil {
				return nil, ctx.Err()
			}
		}
	}
	data, err := u.db.UpdateConfig(ctx, q)
	if err != nil {
		return nil, err
	}
	c.Data(200, "application/x-protobuf", data)
	return nil, nil
}

// file validates a content address before opening it. ServeContent handles
// Range, HEAD, conditional requests and cancellation while streaming.
func (u updateRoutes) file(c *gin.Context) (any, error) {
	digest := c.Param("digest")
	if b, err := hex.DecodeString(digest); err != nil || len(b) != 32 || strings.ToLower(digest) != digest {
		return nil, store.Missing
	}
	if err := u.db.DownloadAllowed(c.Request.Context(), digest, u.pins); err != nil {
		return nil, err
	}
	if err := http.NewResponseController(c.Writer).SetWriteDeadline(time.Now().Add(15 * time.Minute)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return nil, fmt.Errorf("set download deadline: %w", err)
	}
	f, err := os.Open(filepath.Join(u.dir, digest))
	if errors.Is(err, os.ErrNotExist) {
		return nil, store.Missing
	}
	if err != nil {
		return nil, fmt.Errorf("open update: %w", err)
	}
	defer func() {
		if err := f.Close(); err != nil {
			slog.Warn("close update artifact failed")
		}
	}()
	c.Header("Content-Type", "application/octet-stream")
	c.Header("ETag", strconv.Quote(digest))
	http.ServeContent(c.Writer, c.Request, digest, time.Time{}, f)
	return nil, nil
}

// event bounds public payload and request rate before touching persistent state.
func (u updateRoutes) event(c *gin.Context) (any, error) {
	var e updates.Event
	if decodeLimit(c, &e, 2048) != nil || !e.Valid() {
		return nil, store.Bad
	}
	if !u.api.Cache.Allow("update:all", 3000, time.Minute) || !u.api.Cache.Allow("update:"+e.InstallID, 60, time.Minute) {
		return nil, limited
	}
	return gin.H{"ok": true}, u.db.ReportUpdate(c.Request.Context(), e)
}

// dashboard provides the admin view without signing material or token digests.
func (u updateRoutes) dashboard(c *gin.Context) (any, error) {
	data, err := u.db.UpdateDashboard(c.Request.Context())
	data.Channels = map[string]bool{"debug": u.pins["debug"] != "", "release": u.pins["release"] != ""}
	return data, err
}

// token returns a credential once on rotation; deletion cannot reveal it.
func (u updateRoutes) token(c *gin.Context) (any, error) {
	if c.Request.Method == http.MethodDelete {
		return gin.H{"ok": true}, u.db.SetUploadToken(c.Request.Context(), "")
	}
	value := "draft_" + crypto.Opaque()
	return gin.H{"token": value}, u.db.SetUploadToken(c.Request.Context(), value)
}

// change validates an explicit percentage even for a zero-percent allowlist.
func (u updateRoutes) change(c *gin.Context) (any, error) {
	id, err := strconv.ParseInt(c.Param("id"), 10, 64)
	if err != nil || id < 1 {
		return nil, store.Bad
	}
	action := c.Param("action")
	var r updates.Rollout
	if action == "publish" {
		var body struct {
			Resume   bool     `json:"resume"`
			Expand   bool     `json:"expand"`
			Percent  *int     `json:"percent"`
			Devices  []string `json:"devices"`
			Accounts []string `json:"accounts"`
		}
		if decode(c, &body) != nil || body.Percent == nil {
			return nil, store.Bad
		}
		r = updates.Rollout{Percent: *body.Percent, Devices: body.Devices, Accounts: body.Accounts, Resume: body.Resume, Expand: body.Expand}
	}
	err = u.db.ChangeRelease(c.Request.Context(), id, action, r, u.pins, u.dir)
	if errors.Is(err, updates.ErrUnconfigured) {
		return nil, unavailable
	}
	return gin.H{"ok": true}, err
}
