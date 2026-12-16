package store

import (
	"slices"
	"strings"
	"time"
)

// SharedDay includes only the selected nonempty values. Pain zero is a value.
type SharedDay struct {
	Date     string   `json:"date"`
	Flow     string   `json:"flow,omitempty"`
	Spotting bool     `json:"spotting,omitempty"`
	Pain     *int     `json:"pain,omitempty"`
	Symptoms []string `json:"symptoms,omitempty"`
	Mood     string   `json:"mood,omitempty"`
	Impact   string   `json:"impact,omitempty"`
	Note     string   `json:"note,omitempty"`
}

// SharedCycle is the complete V2 response for both preview and partner reads.
// It cannot carry owner metadata, raw forecast inputs or private settings.
type SharedCycle struct {
	Authorized     bool          `json:"authorized"`
	Periods        []CyclePeriod `json:"periods"`
	Days           []SharedDay   `json:"days"`
	Expected       *CyclePeriod  `json:"expected,omitempty"`
	Ovulation      *CyclePeriod  `json:"ovulation,omitempty"`
	Fertile        *CyclePeriod  `json:"fertile,omitempty"`
	ClippedStart   bool          `json:"clipped_start"`
	Fields         []CycleField  `json:"fields"`
	VisibleFrom    string        `json:"visible_from"`
	VisibleThrough string        `json:"visible_through,omitempty"`
}

// Project applies a validated grant to the owner's normalized history at now.
// Both endpoints and notification comparisons use this same projection.
func (book CycleBook) Project(now time.Time) SharedCycle {
	view := SharedCycle{Periods: []CyclePeriod{}, Days: []SharedDay{}, Fields: []CycleField{}}
	s := book.EffectiveScope()
	if s == nil || !s.Valid() {
		return view
	}
	today := s.today(now)
	date := today.Format(time.DateOnly)
	view.Authorized = true
	view.Fields = s.Fields
	view.VisibleFrom = s.visibleFrom(today)
	if slices.Contains(s.Fields, Period) {
		for _, p := range book.Periods {
			if p.Start > date || (p.End != "" && p.End < view.VisibleFrom) {
				continue
			}
			if p.Start < view.VisibleFrom {
				p.Start = view.VisibleFrom
				view.ClippedStart = true
			}
			if p.End > date {
				p.End = ""
			}
			// An ongoing record is visible only through the owner's current calendar day.
			if p.End == "" {
				view.VisibleThrough = date
			}
			view.Periods = append(view.Periods, p)
		}
	}
	for _, d := range book.Days {
		if d.Date >= view.VisibleFrom && d.Date <= date {
			if shared, ok := s.projectDay(d); ok {
				view.Days = append(view.Days, shared)
			}
		}
	}
	// Reordering private entries must not leak through a changed view.
	slices.SortFunc(view.Days, func(a, b SharedDay) int { return strings.Compare(a.Date, b.Date) })
	if !book.Paused {
		view.forecast(book.Periods, today)
	}
	return view
}

// projectDay starts empty to keep future daily fields private by default.
func (s CycleScope) projectDay(d CycleDay) (SharedDay, bool) {
	day := SharedDay{Date: d.Date}
	nonblank := func(value string) string {
		if strings.TrimSpace(value) == "" {
			return ""
		}
		return value
	}
	for _, field := range s.Fields {
		switch field {
		case Flow:
			day.Flow = nonblank(d.Flow)
		case Spotting:
			day.Spotting = d.Spotting
		case Pain:
			day.Pain = d.Pain
		case Symptoms:
			for _, symptom := range d.Symptoms {
				if nonblank(symptom) != "" {
					day.Symptoms = append(day.Symptoms, symptom)
				}
			}
		case Mood:
			day.Mood = nonblank(d.Mood)
		case Impact:
			day.Impact = nonblank(d.Impact)
		case Note:
			day.Note = nonblank(d.Note)
		case Period, Expected, Ovulation, Fertile:
			// Period and forecast ranges are independent of daily values.
		}
	}
	return day, day.Flow != "" || day.Spotting || day.Pain != nil || len(day.Symptoms) > 0 || day.Mood != "" || day.Impact != "" || day.Note != ""
}

// forecast mirrors Android cycleStats. Use up to six intervals from the whole
// record, independent of the lower bound for actual entries. Only return
// explicitly selected ranges and never infer a second cycle after expiry.
func (v *SharedCycle) forecast(periods []CyclePeriod, today time.Time) {
	wantsForecast := slices.Contains(v.Fields, Expected) || slices.Contains(v.Fields, Ovulation) || slices.Contains(v.Fields, Fertile)
	if len(periods) < 4 || !wantsForecast {
		return
	}
	recent := periods[max(0, len(periods)-7):]
	last := recent[len(recent)-1]
	if last.Start > today.Format(time.DateOnly) || last.End > today.Format(time.DateOnly) {
		return
	}
	var previous time.Time
	var shortest, longest int
	for i, p := range recent {
		current, err := time.Parse(time.DateOnly, p.Start)
		if err != nil {
			return
		}
		if i > 0 {
			// Avoid the duration limit for widely separated valid dates.
			interval := int((current.Unix() - previous.Unix()) / 86400)
			if i == 1 || interval < shortest {
				shortest = interval
			}
			longest = max(longest, interval)
		}
		previous = current
	}
	start, end := previous.AddDate(0, 0, shortest), previous.AddDate(0, 0, longest)
	if end.Year() > 9999 {
		return
	}
	if slices.Contains(v.Fields, Expected) {
		v.Expected = &CyclePeriod{Start: start.Format(time.DateOnly), End: end.Format(time.DateOnly)}
	}
	if today.After(end) || shortest < 21 || longest > 35 || longest-shortest > 7 {
		return
	}
	if slices.Contains(v.Fields, Ovulation) {
		v.Ovulation = &CyclePeriod{Start: start.AddDate(0, 0, -16).Format(time.DateOnly), End: end.AddDate(0, 0, -10).Format(time.DateOnly)}
	}
	if slices.Contains(v.Fields, Fertile) {
		v.Fertile = &CyclePeriod{Start: start.AddDate(0, 0, -21).Format(time.DateOnly), End: end.AddDate(0, 0, -9).Format(time.DateOnly)}
	}
}
