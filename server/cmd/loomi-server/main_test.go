package main

import (
	"testing"
	"time"
)

// The production entry point must resolve local calendar zones even when
// the binary is copied into an empty runtime with no zoneinfo files.
func TestServerCalendarZones(t *testing.T) {
	for _, test := range []struct {
		name  string
		hours int
	}{{"Asia/Shanghai", 24}, {"Asia/Taipei", 24}, {"America/New_York", 23}} {
		zone, err := time.LoadLocation(test.name)
		if err != nil {
			t.Fatal(err)
		}
		first := time.Date(2026, time.March, 8, 0, 0, 0, 0, zone)
		if first.AddDate(0, 0, 1).Sub(first) != time.Duration(test.hours)*time.Hour {
			t.Fatal(test.name)
		}
	}
}
