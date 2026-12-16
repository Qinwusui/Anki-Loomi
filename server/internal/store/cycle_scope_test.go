package store

import (
	"encoding/json"
	"errors"
	"reflect"
	"testing"
	"time"
)

// TestCycleWindows covers the owner's midnight, clamped months, fixed dates
// and note coverage changes which only widen in the future.
func TestCycleWindows(t *testing.T) {
	now := time.Date(2024, 5, 30, 16, 0, 0, 0, time.UTC)
	scope := func(h CycleHistory, start string) CycleScope {
		return CycleScope{Fields: []CycleField{Note}, History: h, Start: start, OffsetMinutes: 480}
	}
	last3, last6, all := scope(Last3, ""), scope(Last6, ""), scope(All, "")
	if last3.visibleFrom(last3.today(now)) != "2024-02-29" || last6.visibleFrom(last6.today(now)) != "2023-11-30" ||
		last3.visibleFrom(last3.today(now.AddDate(1, 0, 0))) != "2025-02-28" ||
		last3.visibleFrom(last3.today(now.AddDate(0, 0, 1))) != "2024-03-01" {
		t.Fatal("calendar-month clamp or rolling day failed")
	}
	since := scope(Since, "2024-05-31")
	ongoing := CycleBook{Sharing: true, Scope: &CycleScope{Fields: []CycleField{Period}, History: All, OffsetMinutes: 480},
		CycleData: CycleData{Periods: []CyclePeriod{{Start: "2024-05-28"}}}}
	if ongoing.Project(now).VisibleThrough != "2024-05-31" || ongoing.Project(now.Add(-time.Second)).VisibleThrough != "2024-05-30" {
		t.Fatal("ongoing record crossed the owner's midnight incorrectly")
	}
	if since.ValidateChange(nil, now, true) != nil || since.ValidateChange(nil, now.Add(-time.Second), true) == nil ||
		since.ValidateChange(nil, now.AddDate(0, 0, 1), true) == nil || since.ValidateChange(&since, now.AddDate(0, 0, 1), false) != nil {
		t.Fatal("fixed since date ignored timezone or silently reset")
	}
	earlier, later := scope(Custom, "2024-02-28"), scope(Custom, "2024-03-01")
	moved := last3
	moved.OffsetMinutes = 0
	noNotes := all
	noNotes.Fields = []CycleField{Period}
	for _, row := range []struct {
		old     *CycleScope
		next    CycleScope
		confirm bool
	}{
		{nil, last3, true}, {&noNotes, last3, true}, {&earlier, later, false}, {&later, earlier, true},
		{&last3, last6, true}, {&last6, last3, false}, {&last3, later, true}, {&last6, since, true},
		{&all, last3, false}, {&earlier, last3, false}, {&later, last3, true}, {&last3, all, true},
		{&last3, moved, true}, {&last3, last3, false}, {&last3, noNotes, false},
	} {
		if errors.Is(row.next.ValidateChange(row.old, now, false), Bad) != row.confirm || row.next.ValidateChange(row.old, now, true) != nil {
			t.Fatalf("wrong note confirmation rule for %s", row.next.History)
		}
	}
	for _, invalid := range []CycleScope{
		{}, {Fields: []CycleField{Period, Period}, History: All}, {Fields: []CycleField{"unknown"}, History: All},
		scope("unknown", ""), scope(Since, ""), scope(Last3, "2024-05-31"), scope(Custom, "2024-06-01"),
		scope(Custom, "2023-02-29"), scope(Custom, "0000-01-01"),
		{Fields: []CycleField{Flow}, History: All, OffsetMinutes: -721}, {Fields: []CycleField{Flow}, History: All, OffsetMinutes: 841},
	} {
		if !errors.Is(invalid.ValidateChange(nil, now, true), Bad) {
			t.Fatal("malformed scope accepted")
		}
	}
}

// TestCycleFieldIsolation verifies the serialized allowlist for all eleven
// choices. Forecast inputs are intentionally outside the visible history.
func TestCycleFieldIsolation(t *testing.T) {
	now := time.Date(2024, 4, 1, 0, 0, 0, 0, time.UTC)
	zero := 0
	data := CycleData{
		Periods: []CyclePeriod{{"2024-01-01", "2024-01-03"}, {"2024-01-29", "2024-02-01"}, {"2024-02-26", "2024-02-28"}, {"2024-03-25", ""}},
		Days: []CycleDay{
			{Date: "2024-03-30", Flow: "x", Spotting: true, Pain: &zero, Symptoms: []string{"a"}, Mood: "y", Impact: "z", Note: "secret"},
			{Date: "2024-03-29", Note: "outside"},
			{Date: "2024-03-31", Note: "  ", Symptoms: []string{" "}},
			{Date: "2024-04-02", Note: "future"},
		},
	}
	scope := CycleScope{History: Custom, Start: "2024-03-30"}
	book := CycleBook{CycleData: data, Sharing: true, Scope: &scope}
	for _, field := range []CycleField{Period, Expected, Ovulation, Fertile, Flow, Spotting, Pain, Symptoms, Mood, Impact, Note} {
		t.Run(string(field), func(t *testing.T) {
			scope.Fields = []CycleField{field}
			view := book.Project(now)
			if !view.Authorized || len(view.Fields) != 1 || view.Fields[0] != field || view.VisibleFrom != scope.Start ||
				(field == Period) != view.ClippedStart || (field == Expected) != (view.Expected != nil) ||
				(field == Ovulation) != (view.Ovulation != nil) || (field == Fertile) != (view.Fertile != nil) {
				t.Fatal("cross-field disclosure or missing permission")
			}
			if field != Period && len(view.Periods) != 0 {
				t.Fatal("periods leaked")
			}
			switch field {
			case Period:
				if len(view.Periods) != 1 || view.Periods[0] != (CyclePeriod{scope.Start, ""}) {
					t.Fatal("earlier start exposed")
				}
			case Expected:
				if *view.Expected != (CyclePeriod{"2024-04-22", "2024-04-22"}) {
					t.Fatal("incorrect expected range")
				}
			case Ovulation:
				if *view.Ovulation != (CyclePeriod{"2024-04-06", "2024-04-12"}) {
					t.Fatal("incorrect ovulation range")
				}
			case Fertile:
				if *view.Fertile != (CyclePeriod{"2024-04-01", "2024-04-13"}) {
					t.Fatal("incorrect fertile range")
				}
			case Flow, Spotting, Pain, Symptoms, Mood, Impact, Note:
				if len(view.Days) != 1 {
					t.Fatal("private, blank or out-of-window day leaked")
				}
				raw, err := json.Marshal(view.Days[0])
				if err != nil {
					t.Fatal(err)
				}
				var values map[string]any
				if err := json.Unmarshal(raw, &values); err != nil {
					t.Fatal(err)
				}
				if len(values) != 2 || values["date"] != scope.Start || values[string(field)] == nil {
					t.Fatal("wrong daily field serialization")
				}
				return
			}
			if len(view.Days) != 0 {
				t.Fatal("day leaked without daily permission")
			}
		})
	}
	if data.Periods[3].Start != "2024-03-25" {
		t.Fatal("clipping modified owner record")
	}
}

// TestCycleForecastLimits covers Android's sample size, irregular cycles,
// pause and expiration. Dates before the history cutoff remain private.
func TestCycleForecastLimits(t *testing.T) {
	now := time.Date(2024, 7, 1, 0, 0, 0, 0, time.UTC)
	book := CycleBook{Sharing: true, Scope: &CycleScope{Fields: []CycleField{Expected, Ovulation, Fertile}, History: All}}
	for _, offset := range []int{-220, -168, -140, -112, -84, -56, -28, 0} {
		day := now.AddDate(0, 0, offset).Format(time.DateOnly)
		book.Periods = append(book.Periods, CyclePeriod{day, day})
	}
	if view := book.Project(now.AddDate(0, 0, 28)); view.Fertile == nil || view.Ovulation == nil || !reflect.DeepEqual(view.Expected, &CyclePeriod{"2024-07-29", "2024-07-29"}) {
		t.Fatal("recent six intervals not used")
	}
	if view := book.Project(now.AddDate(0, 0, 29)); view.Expected == nil || view.Fertile != nil || view.Ovulation != nil {
		t.Fatal("forecast repeated after expiry")
	}
	book.Periods[6] = CyclePeriod{"2024-06-08", "2024-06-10"}
	if view := book.Project(now); view.Expected == nil || view.Fertile != nil || view.Ovulation != nil {
		t.Fatal("irregular range exposed")
	}
	book.Paused = true
	if book.Project(now).Expected != nil {
		t.Fatal("paused estimate disclosed")
	}
	book.Paused = false
	book.Periods = book.Periods[:3]
	if book.Project(now).Expected != nil {
		t.Fatal("insufficient history")
	}
}
