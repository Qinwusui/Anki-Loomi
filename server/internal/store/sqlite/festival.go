package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

const festivalThemeKey = "festival_theme"

// LoadFestivalTheme 读取并解密节日主题配置；未持久化时返回默认规则，并补齐缺失的内置节日。
func (d *DB) LoadFestivalTheme(ctx context.Context) (config.FestivalConfig, error) {
	var data []byte
	err := d.db.QueryRowContext(ctx, "SELECT cipher_value FROM app_settings WHERE key=?", festivalThemeKey).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return config.DefaultFestivalConfig(), nil
	}
	if err != nil {
		return config.FestivalConfig{}, fmt.Errorf("query festival theme: %w", err)
	}
	raw, err := crypto.Open(d.key, festivalThemeKey, data)
	if err != nil {
		return config.FestivalConfig{}, fmt.Errorf("decrypt festival theme: %w", err)
	}
	var cfg config.FestivalConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return config.FestivalConfig{}, fmt.Errorf("decode festival theme: %w", err)
	}
	if !cfg.Valid() {
		return config.FestivalConfig{}, fmt.Errorf("stored festival theme invalid: %w", store.Bad)
	}
	return cfg.WithBuiltInDefaults(), nil
}

// SaveFestivalTheme 校验并加密写入节日主题配置，复用 app_settings 表无需迁移。
func (d *DB) SaveFestivalTheme(ctx context.Context, cfg config.FestivalConfig) error {
	normalized := make([]config.FestivalRule, len(cfg.Festivals))
	for i, rule := range cfg.Festivals {
		rule.Name = strings.TrimSpace(rule.Name)
		rule.Calendar = config.FestivalCalendar(strings.TrimSpace(string(rule.Calendar)))
		if rule.Calendar == "" {
			rule.Calendar = config.FestivalCalendarGregorian
		}
		rule.StartDate = strings.TrimSpace(rule.StartDate)
		rule.EndDate = strings.TrimSpace(rule.EndDate)
		normalized[i] = rule
	}
	cfg.Festivals = normalized
	if !cfg.Valid() {
		return store.Bad
	}
	cfg.Version = 1
	cfg.UpdatedAt = d.now().Unix()
	raw, err := json.Marshal(cfg)
	if err != nil {
		return fmt.Errorf("encode festival theme: %w", err)
	}
	sealed, err := crypto.Seal(d.key, festivalThemeKey, raw)
	if err != nil {
		return fmt.Errorf("encrypt festival theme: %w", err)
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		return exec(ctx, t, "INSERT OR REPLACE INTO app_settings VALUES(?,?,?)", festivalThemeKey, sealed, cfg.UpdatedAt)
	})
}
