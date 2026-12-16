package store

import (
	"slices"
	"time"
)

// CycleField is one independent choice. New fields require explicit opt-in.
type CycleField string

const (
	Period    CycleField = "period"
	Expected  CycleField = "expected"
	Ovulation CycleField = "ovulation"
	Fertile   CycleField = "fertile"
	Flow      CycleField = "flow"
	Spotting  CycleField = "spotting"
	Pain      CycleField = "pain"
	Symptoms  CycleField = "symptoms"
	Mood      CycleField = "mood"
	Impact    CycleField = "impact"
	Note      CycleField = "note"
)

// CycleHistory specifies a fixed or rolling inclusive lower bound.
type CycleHistory string

const (
	Since  CycleHistory = "since"
	Last3  CycleHistory = "last3"
	Last6  CycleHistory = "last6"
	All    CycleHistory = "all"
	Custom CycleHistory = "custom"
)

// CycleScope is part of the encrypted pair grant. The stored offset anchors
// local calendar days independently of the viewer's time zone.
type CycleScope struct {
	Fields        []CycleField `json:"fields"`
	History       CycleHistory `json:"history"`
	Start         string       `json:"start"`
	OffsetMinutes int          `json:"offset_minutes"`
}

// EffectiveScope translates legacy consent without granting any extra field.
func (b CycleBook) EffectiveScope() *CycleScope {
	if !b.Sharing {
		return nil
	}
	if b.Scope == nil {
		// Old grants did not store a time zone. Use the original UTC+8 deployment.
		return &CycleScope{Fields: []CycleField{Period, Expected}, History: All, OffsetMinutes: 480}
	}
	return b.Scope
}

// Valid rejects unknown fields, empty selections and ambiguous history data.
func (s CycleScope) Valid() bool {
	if len(s.Fields) == 0 || s.OffsetMinutes < -720 || s.OffsetMinutes > 840 {
		return false
	}
	for i, field := range s.Fields {
		if slices.Contains(s.Fields[:i], field) {
			return false
		}
		switch field {
		case Period, Expected, Ovulation, Fertile, Flow, Spotting, Pain, Symptoms, Mood, Impact, Note:
		default:
			return false
		}
	}
	switch s.History {
	case Since, Custom:
		start, err := time.Parse(time.DateOnly, s.Start)
		return err == nil && start.Year() > 0
	case Last3, Last6, All:
		return s.Start == ""
	}
	return false
}

// today represents a local date as UTC midnight for date-only arithmetic.
func (s CycleScope) today(now time.Time) time.Time {
	return now.UTC().Add(time.Duration(s.OffsetMinutes) * time.Minute).Truncate(24 * time.Hour)
}

// visibleFrom clamps the day to month end like LocalDate.minusMonths.
func (s CycleScope) visibleFrom(today time.Time) string {
	months := 3
	switch s.History {
	case Since, Custom:
		return s.Start
	case All:
		return ""
	case Last6:
		months = 6
	case Last3:
	}
	month := today.AddDate(0, 0, 1-today.Day()).AddDate(0, -months, 0)
	last := month.AddDate(0, 1, -1).Day()
	return month.AddDate(0, 0, min(today.Day(), last)-1).Format(time.DateOnly)
}

// ValidateChange enforces the initial local date for "since", preserving the
// original date on edits. Preview skips only the note confirmation check.
func (s CycleScope) ValidateChange(previous *CycleScope, now time.Time, notesConfirmed bool) error {
	if !s.Valid() {
		return Bad
	}
	today := s.today(now)
	date := today.Format(time.DateOnly)
	if s.Start > date || (s.History == Since && s.Start != date &&
		(previous == nil || previous.History != Since || previous.Start != s.Start)) {
		return Bad
	}
	if !notesConfirmed && slices.Contains(s.Fields, Note) {
		if previous == nil || !slices.Contains(previous.Fields, Note) || previous.OffsetMinutes != s.OffsetMinutes ||
			s.visibleFrom(today) < previous.visibleFrom(today) {
			return Bad
		}
		// A fixed lower bound eventually exposes more than a rolling one.
		if (previous.History == Last3 || previous.History == Last6) && s.History != Last3 && s.History != Last6 {
			return Bad
		}
	}
	return nil
}
