package store

import (
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

// CyclePeriod includes both dates. Only the latest interval can omit its end.
type CyclePeriod struct {
	Start string `json:"start"`
	End   string `json:"end"`
}

// CycleDay is the private record. Never serialize it directly for a partner.
type CycleDay struct {
	Date     string   `json:"date"`
	Flow     string   `json:"flow"`
	Spotting bool     `json:"spotting"`
	Pain     *int     `json:"pain"`
	Symptoms []string `json:"symptoms"`
	Mood     string   `json:"mood"`
	Note     string   `json:"note"`
	Impact   string   `json:"impact"`
}

// CycleData is the encrypted private payload, separate from the sharing grant.
type CycleData struct {
	Periods []CyclePeriod `json:"periods"`
	Days    []CycleDay    `json:"days"`
	Paused  bool          `json:"paused"`
}

// CycleBook is an owner snapshot. Revision covers both edits and consent.
type CycleBook struct {
	CycleData
	Revision int64 `json:"revision"`
	Sharing  bool  `json:"sharing"`
	// Scope is nil for legacy pair-only grants and when sharing is off.
	Scope *CycleScope `json:"scope,omitempty"`
}

// PartnerCycle is the original date-only contract for pre-scope clients.
type PartnerCycle struct {
	Authorized        bool          `json:"authorized"`
	Periods           []CyclePeriod `json:"periods"`
	PredictionAllowed bool          `json:"prediction_allowed"`
}

// Normalize validates real dates, sorts periods and keeps JSON lists non-null.
// UTC+14 bounds today's date for every possible device time zone.
func (data *CycleData) Normalize(now time.Time) error {
	today := now.UTC().Add(14 * time.Hour).Format(time.DateOnly)
	valid := func(date string) bool {
		d, err := time.Parse(time.DateOnly, date)
		return err == nil && d.Year() > 0 && date <= today
	}
	if data.Periods == nil || data.Days == nil {
		return Bad
	}
	slices.SortFunc(data.Periods, func(a, b CyclePeriod) int { return strings.Compare(a.Start, b.Start) })
	for i, p := range data.Periods {
		if !valid(p.Start) || (i > 0 && p.Start <= data.Periods[i-1].End) {
			return Bad
		}
		if p.End == "" {
			if i < len(data.Periods)-1 {
				return Bad
			}
		} else if !valid(p.End) || p.End < p.Start {
			return Bad
		}
	}
	seen := make(map[string]bool, len(data.Days))
	for i := range data.Days {
		day := &data.Days[i]
		if !valid(day.Date) || seen[day.Date] || (day.Pain != nil && (*day.Pain < 0 || *day.Pain > 10)) {
			return Bad
		}
		seen[day.Date] = true
		if utf8.RuneCountInString(day.Note) > 1000 || len(day.Symptoms) > 20 {
			return Bad
		}
		for _, label := range []string{day.Flow, day.Mood, day.Impact} {
			if utf8.RuneCountInString(label) > 40 {
				return Bad
			}
		}
		for _, symptom := range day.Symptoms {
			if utf8.RuneCountInString(symptom) > 40 {
				return Bad
			}
		}
		if day.Symptoms == nil {
			day.Symptoms = []string{}
		}
	}
	return nil
}
