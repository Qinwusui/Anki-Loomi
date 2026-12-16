package store

import (
	"fmt"
	"slices"
	"strings"
	"time"
)

// CycleCardSelection 仅标识选择范围。空日期表示统计与推算。
type CycleCardSelection struct {
	CoupleID      string       `json:"couple_id"`
	OwnerID       string       `json:"owner_id"`
	Date          string       `json:"date"`
	Fields        []CycleField `json:"fields"`
	OffsetMinutes int          `json:"offset_minutes"`
}

// CycleCardItem 表示由服务器填入的单个显示值。
type CycleCardItem struct {
	Field CycleField `json:"field"`
	Value string     `json:"value"`
}

// CycleCard 是聊天详情唯一可序列化的日历投影，不包含原始记录或备注。
type CycleCard struct {
	OwnerID  string          `json:"owner_id"`
	Date     string          `json:"date"`
	Items    []CycleCardItem `json:"items"`
	Snapshot bool            `json:"snapshot"` // 仅本人发送的卡片保留永久快照，直到撤回。
}

// PendingCycleCard 供发送者核对，令牌不包含可还原的数据。
type PendingCycleCard struct {
	Selection CycleCardSelection `json:"selection"`
	Card      CycleCard          `json:"card"`
	Token     string             `json:"token"`
}

// CycleCardSend 只接受来源、预览令牌、幂等键和用户附言。
type CycleCardSend struct {
	Selection   CycleCardSelection
	Token       string
	ClientMsgID string
	ContentMD   string
}

// CycleCardBatch 按消息 ID 组织尚可查看的卡片。
type CycleCardBatch struct {
	Cards map[string]CycleCard `json:"cards"`
}

const (
	averageCycle    CycleField = "average_cycle"
	averageDuration CycleField = "average_duration"
)

// Validate 检查完整的字段白名单，禁止混合日期与统计，禁止从伴侣资料推算均值。
func (s CycleCardSelection) Validate(uid string, now time.Time) error {
	if s.CoupleID == "" || s.OwnerID == "" || len(s.Fields) == 0 || s.OffsetMinutes < -720 || s.OffsetMinutes > 840 {
		return Bad
	}
	if s.Date != "" {
		date, err := time.Parse(time.DateOnly, s.Date)
		if err != nil || date.Year() < 1 || date.After(CycleScope{OffsetMinutes: s.OffsetMinutes}.today(now)) {
			return Bad
		}
	}
	for i, field := range s.Fields {
		if slices.Contains(s.Fields[:i], field) {
			return Bad
		}
		switch field {
		case Period, Flow, Spotting, Pain, Symptoms, Mood, Impact:
			if s.Date == "" {
				return Bad
			}
		case averageCycle, averageDuration:
			if uid != s.OwnerID {
				return Forbidden
			}
			if s.Date != "" {
				return Bad
			}
		case Expected, Ovulation, Fertile:
			if s.Date != "" {
				return Bad
			}
		default:
			return Bad
		}
	}
	return nil
}

// CycleCardSource 只在当前事务中复用同一所有者的授权结果。
type CycleCardSource struct {
	view            SharedCycle
	snapshot        bool
	cycle, duration string
}

// CardSource 对伴侣严格复用共享视图。本人显式发送时按设备时区计算，
// 临时授权仅作用于副本，不改变持续共享设置。
func (b CycleBook) CardSource(now time.Time, snapshot bool, offset int) CycleCardSource {
	if !snapshot {
		return CycleCardSource{view: b.Project(now)}
	}
	b.Sharing = true
	b.Scope = &CycleScope{History: All, OffsetMinutes: offset, Fields: []CycleField{
		Period, Flow, Spotting, Pain, Symptoms, Mood, Impact, Expected, Ovulation, Fertile,
	}}
	source := CycleCardSource{view: b.Project(now), snapshot: true}
	if n := len(b.Periods); n > 0 {
		last := b.Periods[n-1]
		today := b.Scope.today(now).Format(time.DateOnly)
		if last.Start <= today && last.End <= today {
			source.cycle, source.duration = cycleAverages(b.Periods)
		}
	}
	return source
}

// cycleAverages 对齐客户端最近六个间隔、六次完整经期（含首尾日）。
func cycleAverages(periods []CyclePeriod) (string, string) {
	var previous, intervals, durations int64
	var n, m int
	for i := len(periods) - 1; i >= 0 && (n < 6 || m < 6); i-- {
		start, err := time.Parse(time.DateOnly, periods[i].Start)
		if err != nil {
			return "", ""
		}
		if i < len(periods)-1 && n < 6 {
			intervals += (previous - start.Unix()) / 86400
			n++
		}
		previous = start.Unix()
		if periods[i].End != "" && m < 6 {
			end, err := time.Parse(time.DateOnly, periods[i].End)
			if err != nil {
				return "", ""
			}
			durations += (end.Unix()-start.Unix())/86400 + 1
			m++
		}
	}
	average := func(total int64, count int) string {
		if count == 0 {
			return ""
		}
		// Android Formatter 按半入舍入到一位小数。
		tenths := (total*10 + int64(count)/2) / int64(count)
		return fmt.Sprintf("%d.%d 天", tenths/10, tenths%10)
	}
	return average(intervals, n), average(durations, m)
}

// Select 按用户选择顺序返回非空字段。调用者在发送前要求完整，读取时允许逐项隐藏。
func (source CycleCardSource) Select(s CycleCardSelection) CycleCard {
	card := CycleCard{OwnerID: s.OwnerID, Snapshot: source.snapshot}
	var day SharedDay
	if s.Date != "" {
		index, found := slices.BinarySearchFunc(source.view.Days, s.Date, func(d SharedDay, date string) int { return strings.Compare(d.Date, date) })
		if found {
			day = source.view.Days[index]
		}
	}
	for _, field := range s.Fields {
		if value := source.value(field, s.Date, day); value != "" {
			card.Items = append(card.Items, CycleCardItem{Field: field, Value: value})
		}
	}
	if len(card.Items) > 0 {
		card.Date = s.Date
	}
	return card
}

// value 明确列出可展示项，避免未来扩展共享字段时自动带入聊天。
func (source CycleCardSource) value(field CycleField, date string, day SharedDay) string {
	v := source.view
	var window *CyclePeriod
	switch field {
	case Period:
		for i, p := range v.Periods {
			if date < p.Start || (p.End != "" && date > p.End) || (p.End == "" && date > v.VisibleThrough) {
				continue
			}
			if i == 0 && v.ClippedStart {
				end := "仍在进行"
				if p.End != "" {
					end = p.End + " 结束"
				}
				return "从 " + p.Start + " 起可见，" + end
			}
			if p.End == "" {
				return p.Start + " 至今"
			}
			return p.Start + " 至 " + p.End
		}
	case Flow:
		return day.Flow
	case Spotting:
		if day.Spotting {
			return "有"
		}
	case Pain:
		if day.Pain != nil {
			return fmt.Sprintf("%d / 10", *day.Pain)
		}
	case Symptoms:
		return strings.Join(day.Symptoms, "、")
	case Mood:
		return day.Mood
	case Impact:
		return day.Impact
	case averageCycle:
		return source.cycle
	case averageDuration:
		return source.duration
	case Expected:
		window = v.Expected
	case Ovulation:
		window = v.Ovulation
	case Fertile:
		window = v.Fertile
	case Note:
		return ""
	}
	if window != nil {
		return window.Start + " 至 " + window.End
	}
	return ""
}
