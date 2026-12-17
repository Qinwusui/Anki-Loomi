package config

import (
	"strings"
	"testing"
)

func TestLoadAndRejectInvalidEnvironment(t *testing.T) {
	for _, k := range []string{"LOOMI_PORT", "LOOMI_DATA_DIR", "TURN_HOST", "TURN_PORT", "TURN_TLS_PORT", "TURN_SHARED_SECRET", "ADMIN_EMAIL", "ADMIN_PASSWORD", "LOOMI_DOMAIN"} {
		t.Setenv(k, "")
	}
	t.Setenv("APP_MASTER_KEY", strings.Repeat("a", 64))
	t.Setenv("JWT_SECRET", strings.Repeat("b", 32))
	t.Setenv("MAP_API_KEY", "  fake-tile-credential  ")
	t.Setenv("GEMINI_API_KEY", "  fake-decision-credential  ")
	t.Setenv("ALLOW_REGISTER", "")
	c, e := Load()
	if c.BasemapKey != "fake-tile-credential" || c.Defaults.MapKey != "" {
		t.Fatal("unexpected basemap key source")
	}
	if e != nil || c.Port != "8080" || c.Defaults.TURNPort != 3478 || len(c.Master) != 32 {
		t.Fatal("defaults", e)
	}
	// Registration defaults to open and does not affect the configured providers.
	for value, disabled := range map[string]bool{"": false, "1": false, "true": false, "0": true, " FaLsE ": true} {
		t.Setenv("ALLOW_REGISTER", value)
		cfg, err := Load()
		if err != nil || cfg.RegistrationDisabled != disabled || cfg.BasemapKey != "fake-tile-credential" || cfg.GeminiKey != "fake-decision-credential" {
			t.Fatalf("unexpected registration or provider configuration for ALLOW_REGISTER=%q", value)
		}
	}
	for _, k := range []string{"APP_MASTER_KEY", "JWT_SECRET", "TURN_PORT", "LOOMI_PORT", "ADMIN_EMAIL"} {
		t.Run(k, func(t *testing.T) {
			t.Setenv(k, "invalid")
			if _, e := Load(); e == nil {
				t.Fatal("invalid value accepted")
			}
		})
	}
}
