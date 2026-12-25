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

// FestivalCalendar 控制节日规则所采用的历法（公历或农历）。
type FestivalCalendar string

const (
	// FestivalCalendarGregorian 表示每年固定公历月日。
	FestivalCalendarGregorian FestivalCalendar = "gregorian"
	// FestivalCalendarLunar 表示每年固定农历月日（内置 2024–2051 映射表）。
	FestivalCalendarLunar FestivalCalendar = "lunar"
)

// FestivalRule 描述单个节日的主题调度规则，支持公历与农历及自定义起止日期覆盖。
type FestivalRule struct {
	ID         string           `json:"id"`
	Name       string           `json:"name"`
	Mode       FestivalMode     `json:"mode"`
	Calendar   FestivalCalendar `json:"calendar,omitempty"`
	Month      int              `json:"month"`
	Day        int              `json:"day"`
	DaysBefore int              `json:"days_before"`
	DaysAfter  int              `json:"days_after"`
	StartDate  string           `json:"start_date,omitempty"`
	EndDate    string           `json:"end_date,omitempty"`
}

// FestivalConfig 为服务端持久化并公开只读下发的多节日主题配置。
type FestivalConfig struct {
	Version   int            `json:"version"`
	UpdatedAt int64          `json:"updated_at"`
	Festivals []FestivalRule `json:"festivals"`
}

var festivalIDPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)

type lunarYearEntry struct {
	cnyMonth  time.Month
	cnyDay    int
	leapMonth int
	daysMask  uint16
}

// lunarYearTable 收录 2024–2051 年中国农历春节公历日期、闰月与大小月位掩码（bit i=1 表示第 i 个月 30 天）。
var lunarYearTable = map[int]lunarYearEntry{
	2024: {2, 10, 0, 0x06D2},
	2025: {1, 29, 6, 0x0EA5},
	2026: {2, 17, 0, 0x0725},
	2027: {2, 6, 0, 0x064B},
	2028: {1, 26, 5, 0x0C97},
	2029: {2, 13, 0, 0x0CAB},
	2030: {2, 3, 0, 0x055A},
	2031: {1, 23, 3, 0x0AD6},
	2032: {2, 11, 0, 0x0B69},
	2033: {1, 31, 11, 0x1752},
	2034: {2, 19, 0, 0x0B52},
	2035: {2, 8, 0, 0x0B25},
	2036: {1, 28, 6, 0x1A4B},
	2037: {2, 15, 0, 0x0A4B},
	2038: {2, 4, 0, 0x04AB},
	2039: {1, 24, 5, 0x055B},
	2040: {2, 12, 0, 0x05AD},
	2041: {2, 1, 0, 0x0B6A},
	2042: {1, 22, 2, 0x1B52},
	2043: {2, 10, 0, 0x0D92},
	2044: {1, 30, 7, 0x1D25},
	2045: {2, 17, 0, 0x0D25},
	2046: {2, 6, 0, 0x0A55},
	2047: {1, 26, 5, 0x14AD},
	2048: {2, 14, 0, 0x04B6},
	2049: {2, 2, 0, 0x05B5},
	2050: {1, 23, 3, 0x0DAA},
	2051: {2, 11, 0, 0x0EC9},
}

// LunarToGregorian 将内置支持范围（2024–2051）内的农历非闰月日期换算为公历日期（UTC 零点）。
func LunarToGregorian(lunarYear, lunarMonth, lunarDay int) (time.Time, bool) {
	entry, ok := lunarYearTable[lunarYear]
	if !ok || lunarMonth < 1 || lunarMonth > 12 || lunarDay < 1 || lunarDay > 30 {
		return time.Time{}, false
	}
	slot := 0
	dayOffset := 0
	for m := 1; m <= lunarMonth; m++ {
		monthLen := 29
		if (entry.daysMask>>slot)&1 == 1 {
			monthLen = 30
		}
		if m == lunarMonth {
			clamped := lunarDay
			if clamped > monthLen {
				clamped = monthLen
			}
			base := time.Date(lunarYear, entry.cnyMonth, entry.cnyDay, 0, 0, 0, 0, time.UTC)
			return base.AddDate(0, 0, dayOffset+clamped-1), true
		}
		dayOffset += monthLen
		slot++
		if entry.leapMonth == m {
			leapLen := 29
			if (entry.daysMask>>slot)&1 == 1 {
				leapLen = 30
			}
			dayOffset += leapLen
			slot++
		}
	}
	return time.Time{}, false
}

// DefaultFestivalConfig 返回默认内置节日规则，顺序决定同级窗口重叠时的优先级（情人节优先于春节）。
func DefaultFestivalConfig() FestivalConfig {
	return FestivalConfig{
		Version: 1,
		Festivals: []FestivalRule{
			{
				ID:         "christmas",
				Name:       "圣诞节",
				Mode:       FestivalModeAuto,
				Calendar:   FestivalCalendarGregorian,
				Month:      12,
				Day:        25,
				DaysBefore: 3,
				DaysAfter:  3,
			},
			{
				ID:         "new_year",
				Name:       "元旦",
				Mode:       FestivalModeAuto,
				Calendar:   FestivalCalendarGregorian,
				Month:      1,
				Day:        1,
				DaysBefore: 3,
				DaysAfter:  3,
			},
			{
				ID:         "valentines",
				Name:       "情人节",
				Mode:       FestivalModeAuto,
				Calendar:   FestivalCalendarGregorian,
				Month:      2,
				Day:        14,
				DaysBefore: 3,
				DaysAfter:  3,
			},
			{
				ID:         "spring_festival",
				Name:       "春节",
				Mode:       FestivalModeAuto,
				Calendar:   FestivalCalendarLunar,
				Month:      1,
				Day:        1,
				DaysBefore: 3,
				DaysAfter:  3,
			},
		},
	}
}

// WithBuiltInDefaults 保留既有规则顺序与覆盖配置，补全缺失历法字段及缺失的内置节日默认规则。
func (c FestivalConfig) WithBuiltInDefaults() FestivalConfig {
	defaults := DefaultFestivalConfig().Festivals
	defaultByID := make(map[string]FestivalRule, len(defaults))
	for _, def := range defaults {
		defaultByID[def.ID] = def
	}
	seen := make(map[string]struct{}, len(c.Festivals))
	rules := make([]FestivalRule, 0, len(c.Festivals)+len(defaults))
	for _, rule := range c.Festivals {
		if rule.Calendar == "" {
			if def, ok := defaultByID[rule.ID]; ok && def.Calendar != "" {
				rule.Calendar = def.Calendar
			} else {
				rule.Calendar = FestivalCalendarGregorian
			}
		}
		seen[rule.ID] = struct{}{}
		rules = append(rules, rule)
	}
	for _, def := range defaults {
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
		switch rule.Calendar {
		case "", FestivalCalendarGregorian, FestivalCalendarLunar:
		default:
			return false
		}
		if rule.Month < 1 || rule.Month > 12 {
			return false
		}
		if rule.Calendar == FestivalCalendarLunar {
			if rule.Day < 1 || rule.Day > 30 {
				return false
			}
		} else {
			// 使用闰年 2024 校验公历月日，允许配置 2 月 29 日等特殊日期。
			anchor := time.Date(2024, time.Month(rule.Month), rule.Day, 0, 0, 0, 0, time.UTC)
			if int(anchor.Month()) != rule.Month || anchor.Day() != rule.Day {
				return false
			}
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
