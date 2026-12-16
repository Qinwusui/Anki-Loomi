package store

import (
	"errors"
	"slices"
	"testing"
	"time"
)

// TestCycleCardSelection 检查字段白名单、时区边界和日/统计互斥。
func TestCycleCardSelection(t *testing.T) {
	now := time.Date(2026, 2, 28, 16, 0, 0, 0, time.UTC)
	s := CycleCardSelection{CoupleID: "ab", OwnerID: "a", Date: "2026-03-01", Fields: []CycleField{Flow}, OffsetMinutes: 480}
	if err := s.Validate("a", now); err != nil {
		t.Fatal(err)
	}
	s.OffsetMinutes = 479
	if !errors.Is(s.Validate("a", now), Bad) {
		t.Fatal("future day accepted")
	}
	s.OffsetMinutes = 840
	for _, fields := range [][]CycleField{nil, {Note}, {Period, Period}, {Flow, Expected}, {"unknown"}, {averageCycle}} {
		s.Fields = fields
		if !errors.Is(s.Validate("a", now), Bad) {
			t.Fatal("invalid selection accepted")
		}
	}
	s.Date = ""
	s.Fields = []CycleField{averageCycle, averageDuration}
	if !errors.Is(s.Validate("b", now), Forbidden) {
		t.Fatal("partner may infer statistics")
	}
	for _, offset := range []int{-721, 841} {
		s.OffsetMinutes = offset
		if !errors.Is(s.Validate("a", now), Bad) {
			t.Fatal("invalid offset accepted")
		}
	}
}

// TestCycleCardProjection 核对零值疼痛、非空字段、预测、最近六次样本与暂停推算。
func TestCycleCardProjection(t *testing.T) {
	now := time.Date(2026, 2, 10, 0, 0, 0, 0, time.UTC)
	zero := 0
	b := CycleBook{CycleData: CycleData{
		Periods: []CyclePeriod{{Start: "2025-01-01", End: "2025-01-16"}},
		Days:    []CycleDay{{Date: "2026-02-10", Flow: "少", Spotting: true, Pain: &zero, Symptoms: []string{"头痛", " ", "腰酸"}, Mood: "平静", Impact: "轻微", Note: "不可见"}},
	}}
	for i := 6; i >= 0; i-- {
		start := now.AddDate(0, 0, -28*i)
		p := CyclePeriod{Start: start.Format(time.DateOnly)}
		if i != 0 {
			p.End = start.AddDate(0, 0, 2+i%2).Format(time.DateOnly)
		}
		b.Periods = append(b.Periods, p)
	}
	s := CycleCardSelection{OwnerID: "a", Date: "2026-02-10", Fields: []CycleField{Period, Flow, Spotting, Pain, Symptoms, Mood, Impact}}
	c := b.CardSource(now, true, 0).Select(s)
	if !c.Snapshot || c.Date != s.Date || !slices.Equal(c.Items, []CycleCardItem{
		{Period, "2026-02-10 至今"}, {Flow, "少"}, {Spotting, "有"}, {Pain, "0 / 10"}, {Symptoms, "头痛、腰酸"}, {Mood, "平静"}, {Impact, "轻微"},
	}) {
		t.Fatal("invalid day projection")
	}
	s.Date = ""
	s.Fields = []CycleField{averageCycle, averageDuration, Expected, Ovulation, Fertile}
	c = b.CardSource(now, true, 0).Select(s)
	if !slices.Equal(c.Items, []CycleCardItem{
		{averageCycle, "28.0 天"}, {averageDuration, "3.5 天"}, {Expected, "2026-03-10 至 2026-03-10"},
		{Ovulation, "2026-02-22 至 2026-02-28"}, {Fertile, "2026-02-17 至 2026-03-01"},
	}) {
		t.Fatal("invalid forecast or sampling")
	}
	b.Sharing = true
	b.Scope = &CycleScope{History: All, Fields: []CycleField{Expected, Period, Note}}
	partner := b.CardSource(now, false, 0).Select(s)
	if partner.Snapshot || !slices.Equal(partner.Items, c.Items[2:3]) {
		t.Fatal("partner inferred additional data")
	}
	b.Paused = true
	if len(b.CardSource(now, true, 0).Select(s).Items) != 2 || len(b.CardSource(now, false, 0).Select(s).Items) != 0 {
		t.Fatal("forecasts escaped pause")
	}
}
