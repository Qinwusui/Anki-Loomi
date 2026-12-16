// Package geocode resolves a coordinate pair to a short localized city name.
package geocode

import (
	"com.anki.loomi/server/internal/config"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// ErrUnavailable means every configured provider failed or returned no city.
var ErrUnavailable = errors.New("city unavailable")

// BeforeProvider authorizes an outbound request after serialization and provider throttling.
type BeforeProvider func(context.Context) error

// Locator is the small interface consumed by the HTTP API so tests can replace providers.
type Locator interface {
	City(context.Context, config.Settings, float64, float64, BeforeProvider) (string, error)
}

type cacheEntry struct {
	city  string
	until time.Time
}

// Service resolves coordinates through QWeather when configured, otherwise Nominatim.
// It serializes external requests and caches coarse coordinates to respect provider rate limits.
type Service struct {
	client  *http.Client
	now     func() time.Time
	mu      sync.Mutex
	cache   map[string]cacheEntry
	lastOSM time.Time
}

// New returns a service with conservative timeouts and redirect blocking.
func New() *Service {
	return &Service{
		client: &http.Client{
			Timeout:       6 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
		now:   time.Now,
		cache: make(map[string]cacheEntry),
	}
}

// City resolves one coordinate to a short Chinese city name.
func (s *Service) City(ctx context.Context, settings config.Settings, lat, lon float64, authorize BeforeProvider) (string, error) {
	if s == nil || s.client == nil || lat < -90 || lat > 90 || lon < -180 || lon > 180 {
		return "", ErrUnavailable
	}
	key := fmt.Sprintf("%s|%s|%.2f,%.2f", settings.Weather, settings.WeatherHost, lat, lon)
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if entry, ok := s.cache[key]; ok && s.now().Before(entry.until) {
		if entry.city == "" {
			return "", ErrUnavailable
		}
		return entry.city, nil
	}
	var (
		city string
		e    error
	)
	// Nominatim's public usage policy allows at most one lookup per second.
	if settings.Weather != "qweather" && !s.lastOSM.IsZero() {
		if wait := time.Second - s.now().Sub(s.lastOSM); wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return "", ctx.Err()
			case <-timer.C:
			}
		}
	}
	// Consent may have changed while waiting. No database transaction spans network I/O.
	if authorize == nil {
		return "", ErrUnavailable
	}
	if err := authorize(ctx); err != nil {
		return "", err
	}
	if settings.Weather == "qweather" {
		city, e = s.qweather(ctx, settings, lat, lon)
	} else {
		s.lastOSM = s.now()
		city, e = s.nominatim(ctx, lat, lon)
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	city = normalize(city)
	if e != nil || city == "" {
		// A down provider must not delay every foreground tick or retain the request URL in cache.
		s.remember(key, "", time.Minute)
		// Provider error text can include the query URL. Only report the safe sentinel.
		return "", ErrUnavailable
	}
	s.remember(key, city, 24*time.Hour)
	return city, nil
}

// remember bounds memory when moving devices visit many geocoding cells. Caller holds mu.
func (s *Service) remember(key, city string, ttl time.Duration) {
	if len(s.cache) >= 4096 {
		for k := range s.cache {
			delete(s.cache, k)
			break
		}
	}
	s.cache[key] = cacheEntry{city: city, until: s.now().Add(ttl)}
}

// normalize keeps a compact Chinese city name by trimming the common administrative suffix.
func normalize(value string) string {
	name := strings.TrimSpace(value)
	runes := []rune(name)
	if len(runes) > 1 && runes[len(runes)-1] == '市' {
		name = string(runes[:len(runes)-1])
	}
	return name
}

type qweatherResponse struct {
	Code     string `json:"code"`
	Location []struct {
		Name string `json:"name"`
		Adm1 string `json:"adm1"`
		Adm2 string `json:"adm2"`
	} `json:"location"`
}

func (s *Service) qweather(ctx context.Context, settings config.Settings, lat, lon float64) (string, error) {
	host := strings.TrimSpace(settings.WeatherHost)
	if host == "" || strings.ContainsAny(host, " /:?#@\r\n\t") {
		return "", ErrUnavailable
	}
	location := url.QueryEscape(fmt.Sprintf("%.2f,%.2f", lon, lat))
	endpoint := "https://" + host + "/geo/v2/city/lookup?location=" + location + "&lang=zh&number=1"
	req, e := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if e != nil {
		return "", e
	}
	req.Header.Set("X-QW-Api-Key", settings.WeatherKey)
	req.Header.Set("User-Agent", "Loomi/1.0")
	resp, e := s.client.Do(req)
	if e != nil {
		return "", e
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", ErrUnavailable
	}
	var data qweatherResponse
	if e = json.NewDecoder(io.LimitReader(resp.Body, 65536)).Decode(&data); e != nil {
		return "", e
	}
	if data.Code != "200" || len(data.Location) == 0 {
		return "", ErrUnavailable
	}
	loc := data.Location[0]
	if loc.Name != "" {
		return loc.Name, nil
	}
	if loc.Adm2 != "" {
		return loc.Adm2, nil
	}
	return loc.Adm1, nil
}

type nominatimResponse struct {
	Address map[string]string `json:"address"`
}

func (s *Service) nominatim(ctx context.Context, lat, lon float64) (string, error) {
	endpoint := fmt.Sprintf(
		"https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.2f&lon=%.2f&accept-language=zh-CN",
		lat, lon,
	)
	req, e := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if e != nil {
		return "", e
	}
	req.Header.Set("User-Agent", "Loomi/1.0 (reverse geocoding)")
	resp, e := s.client.Do(req)
	if e != nil {
		return "", e
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", ErrUnavailable
	}
	var data nominatimResponse
	if e = json.NewDecoder(io.LimitReader(resp.Body, 65536)).Decode(&data); e != nil {
		return "", e
	}
	for _, key := range []string{"city", "town", "county", "municipality", "state_district", "state"} {
		if value := strings.TrimSpace(data.Address[key]); value != "" {
			return value, nil
		}
	}
	return "", ErrUnavailable
}
