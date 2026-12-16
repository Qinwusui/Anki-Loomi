package store

import (
	"errors"
	"strings"
	"testing"
	"time"
)

// TestCycleDateBoundaries covers real dates and the inclusive latest UTC+14 day.
func TestCycleDateBoundaries(t *testing.T) {
	now := time.Date(2024, 2, 28, 10, 0, 0, 0, time.UTC)
	sample := func() CycleData {
		return CycleData{
			Periods: []CyclePeriod{{Start: "2024-02-29"}, {Start: "2024-01-01", End: "2024-01-01"}},
			Days:    []CycleDay{{Date: "2024-01-15", Spotting: true, Note: strings.Repeat("字", 1000), Symptoms: []string{strings.Repeat("字", 40)}}},
		}
	}
	data := sample()
	if err := data.Normalize(now); err != nil || data.Periods[1].End != "" {
		t.Fatal("valid leap day, open period or isolated spotting rejected")
	}
	high, low := 11, -1
	for name, change := range map[string]func(*CycleData){
		"future":           func(d *CycleData) { d.Periods[0].Start = "2024-03-01" },
		"overlap":          func(d *CycleData) { d.Periods[1].End = "2024-02-29" },
		"two open":         func(d *CycleData) { d.Periods[1].End = "" },
		"end before start": func(d *CycleData) { d.Periods[0].End = "2024-02-28" },
		"future end":       func(d *CycleData) { d.Periods[0].End = "2024-03-01" },
		"future day":       func(d *CycleData) { d.Days[0].Date = "2024-03-01" },
		"duplicate day":    func(d *CycleData) { d.Days = append(d.Days, d.Days[0]) },
		"year zero":        func(d *CycleData) { d.Days[0].Date = "0000-01-01" },
		"bad date":         func(d *CycleData) { d.Days[0].Date = "2023-02-29" },
		"unpadded date":    func(d *CycleData) { d.Days[0].Date = "2024-2-9" },
		"pain above scale": func(d *CycleData) { d.Days[0].Pain = &high },
		"negative pain":    func(d *CycleData) { d.Days[0].Pain = &low },
		"long note":        func(d *CycleData) { d.Days[0].Note += "字" },
		"long symptom":     func(d *CycleData) { d.Days[0].Symptoms[0] += "字" },
		"symptom count":    func(d *CycleData) { d.Days[0].Symptoms = make([]string, 21) },
		"long label":       func(d *CycleData) { d.Days[0].Impact = strings.Repeat("字", 41) },
	} {
		t.Run(name, func(t *testing.T) {
			input := sample()
			change(&input)
			if !errors.Is(input.Normalize(now), Bad) {
				t.Fatal("accepted invalid cycle input")
			}
		})
	}
}
