// Package config validates bootstrap settings before opening the listener.
package config

import (
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/mail"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// Config holds private process settings. Never serialize or log it.
type Config struct {
	TrendDir  string // Never include the rolling distance store in data backups.
	GeminiKey string
	// BasemapKey belongs to the mobile CARTO tile layer, separate from admin provider settings.
	BasemapKey                             string
	Port, DataDir, Domain, Email, Password string
	Master, JWT                            []byte
	Defaults                               Settings
	RegistrationDisabled                   bool
}

// Settings is encrypted as one authenticated record. Empty secrets on update preserve existing ones.
type Settings struct {
	DecisionKey     string `json:"decision_key,omitempty"`
	DecisionEnabled bool   `json:"decision_enabled"`
	SMTPHost        string `json:"smtp_host"`
	SMTPPort        int    `json:"smtp_port"`
	SMTPUser        string `json:"smtp_user"`
	SMTPPassword    string `json:"smtp_password,omitempty"`
	From            string `json:"smtp_from"`
	TURNHost        string `json:"turn_host"`
	TURNPort        int    `json:"turn_port"`
	TLS             int    `json:"turn_tls_port"`
	Secret          string `json:"turn_shared_secret,omitempty"`
	Weather         string `json:"weather_provider"`
	WeatherHost     string `json:"weather_host"`
	WeatherKey      string `json:"weather_key,omitempty"`
	Map             string `json:"map_provider"`
	MapKey          string `json:"map_key,omitempty"`
}

func value(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}
func port(key, def string) int {
	n, e := strconv.Atoi(value(key, def))
	if e != nil {
		return -1
	}
	return n
}
func validPort(n int) bool { return n > 0 && n <= 65535 }

// Valid checks provider settings before persistence.
func (s Settings) Valid() bool {
	for _, h := range []string{s.SMTPHost, s.TURNHost, s.WeatherHost} {
		if strings.ContainsAny(h, " /:?#@\r\n\t") {
			return false
		}
	}
	if s.SMTPHost != "" {
		a, e := mail.ParseAddress(s.From)
		if e != nil || a.Address != s.From {
			return false
		}
	}
	return validPort(s.SMTPPort) && validPort(s.TURNPort) && validPort(s.TLS) && (s.Weather == "open-meteo" || s.Weather == "qweather" && s.WeatherKey != "" && strings.HasSuffix(s.WeatherHost, ".qweatherapi.com"))
}

// Load accepts a 32-byte key or its hex / base64 representation.
func Load() (Config, error) {
	raw := os.Getenv("APP_MASTER_KEY")
	key := []byte(raw)
	if k, e := hex.DecodeString(raw); e == nil && len(k) == 32 {
		key = k
	} else if k, e := base64.StdEncoding.DecodeString(raw); e == nil && len(k) == 32 {
		key = k
	}
	c := Config{Port: value("LOOMI_PORT", "8080"), DataDir: value("LOOMI_DATA_DIR", "data"), Domain: os.Getenv("LOOMI_DOMAIN"), Email: strings.ToLower(strings.TrimSpace(os.Getenv("ADMIN_EMAIL"))), Password: os.Getenv("ADMIN_PASSWORD"), Master: key, JWT: []byte(os.Getenv("JWT_SECRET")), Defaults: Settings{SMTPPort: 587, TURNHost: os.Getenv("TURN_HOST"), TURNPort: port("TURN_PORT", "3478"), TLS: port("TURN_TLS_PORT", "5349"), Secret: os.Getenv("TURN_SHARED_SECRET"), Weather: "open-meteo"}}
	c.TrendDir = value("LOOMI_TREND_DIR", filepath.Clean(c.DataDir)+"-trend")
	c.GeminiKey = strings.TrimSpace(os.Getenv("GEMINI_API_KEY"))
	c.BasemapKey = strings.TrimSpace(os.Getenv("MAP_API_KEY"))
	allowReg := strings.TrimSpace(os.Getenv("ALLOW_REGISTER"))
	c.RegistrationDisabled = strings.EqualFold(allowReg, "false") || allowReg == "0"
	if len(key) != 32 || len(c.JWT) < 32 || !validPort(port("LOOMI_PORT", "8080")) || !c.Defaults.Valid() || strings.ContainsAny(c.Domain, " /:?#@\r\n") {
		return Config{}, errors.New("invalid master key, JWT secret, port or host")
	}
	if c.Email != "" || c.Password != "" {
		if a, e := mail.ParseAddress(c.Email); e != nil || a.Address != c.Email || len(c.Password) < 12 {
			return Config{}, errors.New("invalid admin environment")
		}
	}
	return c, nil
}
