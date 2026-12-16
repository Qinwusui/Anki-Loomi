package httpapi

import (
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/weather"
	"fmt"
	"github.com/gin-gonic/gin"
	"math"
	"net/http"
	"runtime"
	"strconv"
	"time"
)

func (a *API) health(c *gin.Context) (any, error) {
	if e := a.Pairs.Ping(c.Request.Context()); e != nil {
		return nil, unavailable
	}
	v := gin.H{"status": "ok"}
	if c.FullPath() == "/api/v1/admin/health" {
		var m runtime.MemStats
		runtime.ReadMemStats(&m)
		v["heap_bytes"] = m.HeapAlloc
		v["online_devices"] = a.Hub.Count()
		v["database"] = "ok"
		v["domain"] = a.Config.Domain
	}
	return v, nil
}

// settings merges partial updates. A blank secret retains the encrypted value.
func (a *API) settings(c *gin.Context) (any, error) {
	a.settingsMu.Lock()
	defer a.settingsMu.Unlock()
	ctx := c.Request.Context()
	s, e := a.Settings.Load(ctx)
	if e != nil {
		return nil, e
	}
	if c.Request.Method == http.MethodPut {
		old := s
		// Do not implicitly forward an existing password to a different relay.
		s.SMTPPassword = ""
		if e = decode(c, &s); e != nil {
			return nil, e
		}
		if s.SMTPPassword == "" && s.SMTPHost == old.SMTPHost && s.SMTPUser == old.SMTPUser {
			s.SMTPPassword = old.SMTPPassword
		}
		if s.Secret == "" {
			s.Secret = old.Secret
		}
		if s.DecisionKey == "" {
			s.DecisionKey = old.DecisionKey
		}
		if len(s.DecisionKey) > 256 || (s.DecisionEnabled && a.decisionKey(s) == "") {
			return nil, store.Bad
		}
		if s.WeatherKey == "" {
			s.WeatherKey = old.WeatherKey
		}
		if s.MapKey == "" {
			s.MapKey = old.MapKey
		}
		if e = a.Settings.Save(ctx, s); e != nil {
			return nil, e
		}
	}
	s.SMTPPassword = ""
	s.Secret = ""
	s.DecisionKey = ""
	s.WeatherKey = ""
	s.MapKey = ""
	return s, nil
}
func (a *API) ice(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	uid := user(c).ID
	if e := a.Pairs.Within(ctx, uid, true, func(store.Group) error { return nil }); e != nil {
		return nil, e
	}
	s, e := a.Settings.Load(ctx)
	if e != nil {
		return nil, e
	}
	if s.TURNHost == "" || s.Secret == "" {
		return nil, unavailable
	}
	name, key := crypto.TURN(s.Secret, uid, time.Now())
	return gin.H{"ice_servers": []gin.H{{"urls": []string{fmt.Sprintf("turn:%s:%d?transport=udp", s.TURNHost, s.TURNPort), fmt.Sprintf("turns:%s:%d?transport=tcp", s.TURNHost, s.TLS)}, "username": name, "credential": key}}}, nil
}
func (a *API) weather(c *gin.Context) (any, error) {
	lat, e := strconv.ParseFloat(c.Query("latitude"), 64)
	if e != nil || math.IsNaN(lat) || math.Abs(lat) > 90 {
		return nil, store.Bad
	}
	lon, e := strconv.ParseFloat(c.Query("longitude"), 64)
	if e != nil || math.IsNaN(lon) || math.Abs(lon) > 180 {
		return nil, store.Bad
	}
	ctx := c.Request.Context()
	s, e := a.Settings.Load(ctx)
	if e != nil {
		return nil, e
	}
	result, e := weather.New(s).Current(ctx, lat, lon)
	if e != nil {
		return nil, unavailable
	}
	return result, nil
}

// basemap returns only the client tile credential to authenticated sessions. Never cache it.
func (a *API) basemap(c *gin.Context) (any, error) {
	c.Header("Cache-Control", "private, no-store")
	if a.Config.BasemapKey == "" {
		return nil, unavailable
	}
	return gin.H{"key": a.Config.BasemapKey}, nil
}

// sources reports the active external providers so clients can show the right attribution.
func (a *API) sources(c *gin.Context) (any, error) {
	s, e := a.Settings.Load(c.Request.Context())
	if e != nil {
		return nil, e
	}
	weatherSource := "open-meteo"
	citySource := "openstreetmap"
	if s.Weather == "qweather" {
		weatherSource = "qweather"
		citySource = "qweather"
	}
	return gin.H{"city_source": citySource, "weather_source": weatherSource}, nil
}
