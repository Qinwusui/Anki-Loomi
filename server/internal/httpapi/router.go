// Package httpapi adapts versioned REST endpoints and authenticated upgrades.
package httpapi

import (
	"com.anki.loomi/server/internal/cache"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/geocode"
	"com.anki.loomi/server/internal/mailer"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/webadmin"
	"com.anki.loomi/server/internal/ws"
	"context"
	"encoding/json"
	"errors"
	"github.com/gin-gonic/gin"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

type Mail interface {
	Send(context.Context, string, string) error
}

// ProfileWriter completes a legacy account's profile once.
type ProfileWriter interface {
	SetGender(context.Context, string, store.Gender) (store.User, error)
}

type API struct {
	Profiles      ProfileWriter
	Cycles        CycleStore
	Config        config.Config
	Auth          store.Auth
	Pairs         store.Couples
	Settings      store.Settings
	Hub           *ws.Hub
	Cache         *cache.Cache
	Mail          Mail
	Geo           geocode.Locator
	settingsMu    sync.Mutex
	decisionLocks [128]sync.Mutex
}
type handler func(*gin.Context) (any, error)

func route(fn handler) gin.HandlerFunc {
	return func(c *gin.Context) {
		result, e := fn(c)
		if e != nil {
			fail(c, e)
			return
		}
		if !c.Writer.Written() {
			c.JSON(200, result)
		}
	}
}
func fail(c *gin.Context, e error) {
	for target, status := range map[error]int{store.Bad: 400, store.Unauthorized: 401, store.Forbidden: 403, errRegistrationClosed: 403, store.Missing: 404, store.Conflict: 409, store.Cooling: 409, mailer.Unconfigured: 503, unavailable: 503, limited: 429} {
		if errors.Is(e, target) {
			c.AbortWithStatusJSON(status, gin.H{"error": target.Error()})
			return
		}
	}
	if c.Request.Context().Err() == nil {
		slog.Error("request failed", "route", c.FullPath())
	}
	c.AbortWithStatusJSON(500, gin.H{"error": "internal_error"})
}

// decode rejects trailing JSON and unknown fields on mutation requests.
func decode(c *gin.Context, v any) error {
	return decodeLimit(c, v, 65536)
}

// decodeLimit keeps the common strict decoder while allowing a bounded full history.
func decodeLimit(c *gin.Context, v any, limit int64) error {
	d := json.NewDecoder(http.MaxBytesReader(c.Writer, c.Request.Body, limit))
	d.DisallowUnknownFields()
	if d.Decode(v) != nil || !errors.Is(d.Decode(new(any)), io.EOF) {
		return store.Bad
	}
	return nil
}
func number(c *gin.Context, name string) (int64, error) {
	n, e := strconv.ParseInt(c.DefaultQuery(name, "0"), 10, 64)
	if e != nil || n < 0 {
		return 0, store.Bad
	}
	return n, nil
}
func user(c *gin.Context) store.User { return c.MustGet("user").(store.User) }

// locationV2 is a compatibility signal only. Pair membership and consent are still checked in storage.
func locationV2(c *gin.Context) bool {
	values := c.Request.Header.Values("X-Loomi-Location")
	return len(values) == 1 && values[0] == "2"
}

func (a *API) authorized(c *gin.Context) {
	token, ok := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	if !ok {
		fail(c, store.Unauthorized)
		return
	}
	cl, e := crypto.Parse(a.Config.JWT, token, time.Now())
	if e != nil {
		fail(c, store.Unauthorized)
		return
	}
	u, e := a.Auth.Authenticate(c.Request.Context(), cl.Subject, cl.Session, cl.Device)
	if e != nil {
		fail(c, e)
		return
	}
	c.Set("user", u)
	c.Set("claims", cl)
}
func (a *API) Router() *gin.Engine {
	gin.SetMode(gin.ReleaseMode)
	r := gin.New()
	r.Use(func(c *gin.Context) {
		defer func() {
			if recover() != nil {
				slog.Error("handler stopped", "route", c.FullPath())
				if !c.Writer.Written() {
					c.AbortWithStatusJSON(500, gin.H{"error": "internal_error"})
				}
			}
		}()
		c.Header("Cache-Control", "no-store")
		c.Header("X-Content-Type-Options", "nosniff")
		c.Header("Referrer-Policy", "no-referrer")
		c.Next()
	})
	r.NoRoute(func(c *gin.Context) { fail(c, store.Missing) })
	r.GET("/", func(c *gin.Context) {
		c.Header("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; frame-ancestors 'none'; base-uri 'none'")
		c.Data(200, "text/html; charset=utf-8", webadmin.HTML)
	})
	r.GET("/console.js", func(c *gin.Context) { c.Data(200, "application/javascript", webadmin.JS) })
	r.GET("/console.css", func(c *gin.Context) { c.Data(200, "text/css", webadmin.CSS) })
	r.GET("/health", route(a.health))
	v := r.Group("/api/v1")
	v.GET("/theme/festival", route(a.publicFestivalTheme))
	for _, name := range []string{"login", "refresh", "register", "reset-password", "send-code"} {
		v.POST("/auth/"+name, route(func(c *gin.Context) (any, error) { return a.auth(c, name) }))
	}
	v.Use(a.authorized)
	r.GET("/ws", a.authorized, func(c *gin.Context) {
		last, e := number(c, "last_seq")
		if e != nil {
			fail(c, e)
			return
		}
		cl := c.MustGet("claims").(crypto.Claims)
		a.Hub.Serve(c.Writer, c.Request, ws.Identity{User: cl.Subject, Session: cl.Session, Device: cl.Device, Expiry: cl.ExpiresAt.Time, LocationV2: locationV2(c), Pat: c.GetHeader("X-Loomi-Pat") == "1"}, last)
	})
	v.POST("/ws/voice", route(a.renewVoice))
	v.GET("/chat/bot", route(a.bots))
	v.POST("/chat/bot", route(a.bots))
	v.POST("/chat/bot/private", route(a.bots))
	v.GET("/chat/focus", route(a.chatFocus))
	v.POST("/chat/focus", route(a.chatFocus))
	v.GET("/chat/stars", route(a.chatStars))
	v.POST("/chat/stars", route(a.chatStars))
	v.GET("/chat/recalls", route(a.chatRecalls))
	v.GET("/chat/links", route(a.chatLinks))
	v.POST("/chat/links", route(a.chatLinks))
	v.POST("/chat/image-tags", route(a.saveChatImageTags))
	v.GET("/bots/profiles", route(a.botProfiles))
	v.POST("/bots/profiles", route(a.botProfiles))
	v.GET("/bots/weekly", route(a.botWeekly))
	v.GET("/life-ai", route(a.lifeAI))
	v.POST("/life-ai", route(a.lifeAI))
	v.POST("/life-ai/entries", route(a.lifeEntries))
	v.GET("/finance/analysis", route(a.billAnalysis))
	v.POST("/finance/analysis", route(a.billAnalysis))
	v.GET("/decisions", route(a.decisions))
	v.POST("/decisions", route(a.decisions))
	v.POST("/memories", route(a.memories))
	v.GET("/profile", route(a.profile))
	v.PUT("/profile", route(a.profile))
	v.PUT("/profile/gender", route(a.setGender))
	cycles := v.Group("/cycle", cycleVersion)
	cycles.GET("", route(a.cycle))
	cycles.PUT("", route(a.saveCycle))
	cycles.PUT("/share", route(a.shareCycle))
	cycles.PUT("/share/preview", route(a.previewCycle))
	cycles.GET("/partner", route(a.partnerCycle))
	cycles.POST("/chat/preview", route(a.previewCycleCard))
	cycles.POST("/chat/send", route(a.sendCycleCard))
	cycles.POST("/chat/cards", route(a.cycleCards))
	v.GET("/devices", route(a.devices))
	v.DELETE("/devices/:id", route(a.devices))
	admin := v.Group("/admin", func(c *gin.Context) {
		if user(c).Role != "admin" {
			fail(c, store.Forbidden)
		}
	})
	a.mountUpdates(r, admin)
	admin.GET("/devices", route(a.devices))
	admin.DELETE("/devices/:id", route(a.devices))
	admin.POST("/decision/test", route(a.testDecision))
	admin.POST("/decision/demo", route(demoDecision))
	admin.GET("/health", route(a.health))
	admin.GET("/settings", route(a.settings))
	admin.PUT("/settings", route(a.settings))
	admin.GET("/festival-theme", route(a.adminFestivalTheme))
	admin.PUT("/festival-theme", route(a.adminFestivalTheme))
	admin.GET("/life-ai", route(a.lifeAdmin))
	admin.PUT("/life-ai", route(a.lifeAdmin))
	admin.GET("/finance-ai", route(a.financeAIAdmin))
	admin.PUT("/finance-ai", route(a.financeAIAdmin))
	admin.PUT("/finance-ai/accounts/:id", route(a.financeAITestAccount))
	v.GET("/webrtc/ice-servers", route(a.ice))
	v.GET("/weather", route(a.weather))
	v.GET("/meta/sources", route(a.sources))
	v.GET("/meta/basemap", route(a.basemap))
	a.shared(v)
	return r
}

// renewVoice binds a newly authenticated access token to the one original
// socket under an active pair transaction. The client cannot choose an expiry.
func (a *API) renewVoice(c *gin.Context) (any, error) {
	var in struct {
		Couple     string `json:"couple"`
		Connection string `json:"connection"`
	}
	if decode(c, &in) != nil || in.Couple == "" || in.Connection == "" {
		return nil, store.Bad
	}
	cl := c.MustGet("claims").(crypto.Claims)
	who := ws.Identity{User: cl.Subject, Session: cl.Session, Device: cl.Device, Expiry: cl.ExpiresAt.Time}
	err := a.Pairs.Within(c.Request.Context(), who.User, true, func(g store.Group) error {
		if g.Pair.ID != in.Couple || g.Pair.Status != "active" || !a.Hub.RenewVoice(who, g.Pair.ID, in.Connection) {
			return store.Forbidden
		}
		return nil
	})
	return gin.H{"expires_at": who.Expiry.Unix()}, err
}
