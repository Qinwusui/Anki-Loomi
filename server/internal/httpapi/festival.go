package httpapi

import (
	"context"
	"fmt"
	"net/http"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// festivalThemeStore 在消费端声明最小节日主题存储契约。
type festivalThemeStore interface {
	LoadFestivalTheme(context.Context) (config.FestivalConfig, error)
	SaveFestivalTheme(context.Context, config.FestivalConfig) error
}

// publicFestivalTheme 供客户端在登录前和后台巡检时拉取节日主题窗口。
func (a *API) publicFestivalTheme(c *gin.Context) (any, error) {
	db, ok := a.Settings.(festivalThemeStore)
	if !ok {
		return nil, unavailable
	}
	cfg, err := db.LoadFestivalTheme(c.Request.Context())
	if err != nil {
		return nil, fmt.Errorf("load public festival theme: %w", err)
	}
	return cfg, nil
}

// adminFestivalTheme 允许管理员查询或整体更新节日主题规则。
func (a *API) adminFestivalTheme(c *gin.Context) (any, error) {
	db, ok := a.Settings.(festivalThemeStore)
	if !ok {
		return nil, unavailable
	}
	ctx := c.Request.Context()
	if c.Request.Method == http.MethodGet {
		cfg, err := db.LoadFestivalTheme(ctx)
		if err != nil {
			return nil, fmt.Errorf("load admin festival theme: %w", err)
		}
		return cfg, nil
	}
	var in config.FestivalConfig
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	if !in.Valid() {
		return nil, store.Bad
	}
	a.settingsMu.Lock()
	defer a.settingsMu.Unlock()
	if err := db.SaveFestivalTheme(ctx, in); err != nil {
		return nil, fmt.Errorf("save festival theme: %w", err)
	}
	saved, err := db.LoadFestivalTheme(ctx)
	if err != nil {
		return nil, fmt.Errorf("reload festival theme: %w", err)
	}
	return saved, nil
}
