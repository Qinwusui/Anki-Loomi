package config

import (
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

// FestivalMode 控制节日主题的生效策略。
type FestivalMode string

const (
	// FestivalModeAuto 表示按节日前后时间窗口自动生效与恢复。
	FestivalModeAuto FestivalMode = "auto"
	// FestivalModeForceOn 表示由管理员强制开启，便于验收或延长活动。
	FestivalModeForceOn FestivalMode = "force_on"
	// FestivalModeOff 表示由管理员强制关闭，用于紧急止损。
	FestivalModeOff FestivalMode = "off"
)

// FestivalRule 描述单个节日的主题调度规则，便于后续扩展更多节日。
type FestivalRule struct {
	ID         string       `json:"id"`
	Name       string       `json:"name"`
	Mode       FestivalMode `json:"mode"`
	Month      int          `json:"month"`
	Day        int          `json:"day"`
	DaysBefore int          `json:"days_before"`
	DaysAfter  int          `json:"days_after"`
	StartDate  string       `json:"start_date,omitempty"`
	EndDate    string       `json:"end_date,omitempty"`
}

// FestivalConfig 为服务端持久化并公开只读下发的多节日主题配置。
type FestivalConfig struct {
	Version   int            `json:"version"`
	UpdatedAt int64          `json:"updated_at"`
	Festivals []FestivalRule `json:"festivals"`
}

var festivalIDPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)

// DefaultFestivalConfig 返回默认内置节日规则：圣诞节（12/22～12/28）与元旦（12/29～1/4）。
func DefaultFestivalConfig() FestivalConfig {
	return FestivalConfig{
		Version: 1,
		Festivals: []FestivalRule{
			{
				ID:         "christmas",
				Name:       "圣诞节",
				Mode:       FestivalModeAuto,
				Month:      12,
				Day:        25,
				DaysBefore: 3,
				DaysAfter:  3,
			},
			{
				ID:         "new_year",
				Name:       "元旦",
				Mode:       FestivalModeAuto,
				Month:      1,
				Day:        1,
				DaysBefore: 3,
				DaysAfter:  3,
			},
		},
	}
}

// WithBuiltInDefaults 保留既有规则顺序与覆盖配置，并将缺失的内置节日默认规则追加到末尾。
func (c FestivalConfig) WithBuiltInDefaults() FestivalConfig {
	seen := make(map[string]struct{}, len(c.Festivals))
	rules := make([]FestivalRule, 0, len(c.Festivals)+len(DefaultFestivalConfig().Festivals))
	for _, rule := range c.Festivals {
		seen[rule.ID] = struct{}{}
		rules = append(rules, rule)
	}
	for _, def := range DefaultFestivalConfig().Festivals {
		if _, exists := seen[def.ID]; exists {
			continue
		}
		rules = append(rules, def)
	}
	c.Festivals = rules
	return c
}

// Valid 校验节日规则数量、唯一标识、模式、日期合法性及自定义起止窗口范围。
func (c FestivalConfig) Valid() bool {
	if len(c.Festivals) < 1 || len(c.Festivals) > 16 {
		return false
	}
	seen := make(map[string]struct{}, len(c.Festivals))
	for _, rule := range c.Festivals {
		if !festivalIDPattern.MatchString(rule.ID) {
			return false
		}
		if _, dup := seen[rule.ID]; dup {
			return false
		}
		seen[rule.ID] = struct{}{}
		nameLen := utf8.RuneCountInString(strings.TrimSpace(rule.Name))
		if nameLen < 1 || nameLen > 40 {
			return false
		}
		switch rule.Mode {
		case FestivalModeAuto, FestivalModeForceOn, FestivalModeOff:
		default:
			return false
		}
		if rule.Month < 1 || rule.Month > 12 {
			return false
		}
		// 使用闰年 2024 校验月日，允许配置 2 月 29 日等特殊日期。
		anchor := time.Date(2024, time.Month(rule.Month), rule.Day, 0, 0, 0, 0, time.UTC)
		if int(anchor.Month()) != rule.Month || anchor.Day() != rule.Day {
			return false
		}
		if rule.DaysBefore < 0 || rule.DaysBefore > 30 || rule.DaysAfter < 0 || rule.DaysAfter > 30 {
			return false
		}
		startRaw := strings.TrimSpace(rule.StartDate)
		endRaw := strings.TrimSpace(rule.EndDate)
		if (startRaw == "") != (endRaw == "") {
			return false
		}
		if startRaw != "" {
			start, err := time.Parse("2006-01-02", startRaw)
			if err != nil || start.Format("2006-01-02") != startRaw {
				return false
			}
			end, err := time.Parse("2006-01-02", endRaw)
			if err != nil || end.Format("2006-01-02") != endRaw {
				return false
			}
			if end.Before(start) || end.Sub(start) > 90*24*time.Hour {
				return false
			}
		}
	}
	return true
}
