package config

import "testing"

func TestFestivalConfigValidation(t *testing.T) {
	def := DefaultFestivalConfig()
	if !def.Valid() {
		t.Fatalf("expected default festival config to be valid: %+v", def)
	}
	if len(def.Festivals) != 4 ||
		def.Festivals[0].ID != "christmas" ||
		def.Festivals[1].ID != "new_year" ||
		def.Festivals[2].ID != "valentines" ||
		def.Festivals[3].ID != "spring_festival" {
		t.Fatalf("expected default christmas/new_year/valentines/spring_festival rules, got: %+v", def.Festivals)
	}
	if ny := def.Festivals[1]; ny.Calendar != FestivalCalendarGregorian || ny.Month != 1 || ny.Day != 1 || ny.DaysBefore != 3 || ny.DaysAfter != 3 || ny.Mode != FestivalModeAuto {
		t.Fatalf("unexpected default new_year rule: %+v", ny)
	}
	if val := def.Festivals[2]; val.Calendar != FestivalCalendarGregorian || val.Month != 2 || val.Day != 14 || val.DaysBefore != 3 || val.DaysAfter != 3 {
		t.Fatalf("unexpected default valentines rule: %+v", val)
	}
	if sf := def.Festivals[3]; sf.Calendar != FestivalCalendarLunar || sf.Month != 1 || sf.Day != 1 || sf.DaysBefore != 3 || sf.DaysAfter != 3 {
		t.Fatalf("unexpected default spring_festival rule: %+v", sf)
	}

	cases := []struct {
		name string
		edit func(*FestivalConfig)
		want bool
	}{
		{
			name: "force_on with custom range",
			edit: func(c *FestivalConfig) {
				c.Festivals[0].Mode = FestivalModeForceOn
				c.Festivals[0].StartDate = "2026-12-20"
				c.Festivals[0].EndDate = "2026-12-30"
			},
			want: true,
		},
		{
			name: "off mode allowed",
			edit: func(c *FestivalConfig) { c.Festivals[0].Mode = FestivalModeOff },
			want: true,
		},
		{
			name: "leap day allowed",
			edit: func(c *FestivalConfig) {
				c.Festivals[0].Month = 2
				c.Festivals[0].Day = 29
			},
			want: true,
		},
		{
			name: "empty festivals rejected",
			edit: func(c *FestivalConfig) { c.Festivals = nil },
			want: false,
		},
		{
			name: "duplicate id rejected",
			edit: func(c *FestivalConfig) {
				c.Festivals = append(c.Festivals, c.Festivals[0])
			},
			want: false,
		},
		{
			name: "invalid id rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].ID = "Christmas!" },
			want: false,
		},
		{
			name: "blank name rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].Name = "   " },
			want: false,
		},
		{
			name: "invalid mode rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].Mode = "always" },
			want: false,
		},
		{
			name: "invalid calendar day rejected",
			edit: func(c *FestivalConfig) {
				c.Festivals[0].Month = 2
				c.Festivals[0].Day = 30
			},
			want: false,
		},
		{
			name: "days out of range rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].DaysAfter = 31 },
			want: false,
		},
		{
			name: "one-sided custom date rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].StartDate = "2026-12-22" },
			want: false,
		},
		{
			name: "reversed custom date rejected",
			edit: func(c *FestivalConfig) {
				c.Festivals[0].StartDate = "2026-12-28"
				c.Festivals[0].EndDate = "2026-12-22"
			},
			want: false,
		},
		{
			name: "invalid calendar rejected",
			edit: func(c *FestivalConfig) { c.Festivals[0].Calendar = "hebrew" },
			want: false,
		},
		{
			name: "lunar day 30 allowed",
			edit: func(c *FestivalConfig) {
				c.Festivals[3].Calendar = FestivalCalendarLunar
				c.Festivals[3].Month = 1
				c.Festivals[3].Day = 30
			},
			want: true,
		},
		{
			name: "lunar day 31 rejected",
			edit: func(c *FestivalConfig) {
				c.Festivals[3].Calendar = FestivalCalendarLunar
				c.Festivals[3].Month = 1
				c.Festivals[3].Day = 31
			},
			want: false,
		},
		{
			name: "custom range over 90 days rejected",
			edit: func(c *FestivalConfig) {
				c.Festivals[0].StartDate = "2026-01-01"
				c.Festivals[0].EndDate = "2026-04-02"
			},
			want: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := DefaultFestivalConfig()
			tc.edit(&cfg)
			if got := cfg.Valid(); got != tc.want {
				t.Fatalf("Valid() = %v, want %v (cfg=%+v)", got, tc.want, cfg)
			}
		})
	}
}

func TestFestivalConfigWithBuiltInDefaults(t *testing.T) {
	legacy := FestivalConfig{
		Version: 1,
		Festivals: []FestivalRule{
			{
				ID:         "christmas",
				Name:       "圣诞节",
				Mode:       FestivalModeForceOn,
				Month:      12,
				Day:        25,
				DaysBefore: 4,
				DaysAfter:  2,
			},
		},
	}
	merged := legacy.WithBuiltInDefaults()
	if !merged.Valid() || len(merged.Festivals) != 4 {
		t.Fatalf("expected merged config with 4 valid rules, got: %+v", merged)
	}
	if merged.Festivals[0].ID != "christmas" || merged.Festivals[0].Mode != FestivalModeForceOn || merged.Festivals[0].Calendar != FestivalCalendarGregorian {
		t.Fatalf("existing christmas rule should be preserved with default calendar: %+v", merged.Festivals[0])
	}
	if merged.Festivals[1].ID != "new_year" || merged.Festivals[2].ID != "valentines" || merged.Festivals[3].ID != "spring_festival" {
		t.Fatalf("missing built-in defaults should be appended in order: %+v", merged.Festivals)
	}

	disabled := FestivalConfig{
		Version: 1,
		Festivals: []FestivalRule{
			{ID: "spring_festival", Name: "春节", Mode: FestivalModeOff, Month: 1, Day: 1, DaysBefore: 3, DaysAfter: 3},
			{ID: "christmas", Name: "圣诞节", Mode: FestivalModeAuto, Month: 12, Day: 25, DaysBefore: 3, DaysAfter: 3},
		},
	}
	kept := disabled.WithBuiltInDefaults()
	if len(kept.Festivals) != 4 || kept.Festivals[0].ID != "spring_festival" || kept.Festivals[0].Mode != FestivalModeOff || kept.Festivals[0].Calendar != FestivalCalendarLunar {
		t.Fatalf("explicit order, off mode and lunar calendar fallback should be preserved: %+v", kept)
	}
}

func TestLunarToGregorianMatchesKnownSpringFestivals(t *testing.T) {
	cases := []struct {
		year int
		want string
	}{
		{2025, "2025-01-29"},
		{2026, "2026-02-17"},
		{2027, "2027-02-06"},
		{2028, "2028-01-26"},
		{2029, "2029-02-13"},
		{2048, "2048-02-14"},
	}
	for _, tc := range cases {
		got, ok := LunarToGregorian(tc.year, 1, 1)
		if !ok || got.Format("2006-01-02") != tc.want {
			t.Fatalf("LunarToGregorian(%d, 1, 1) = (%v, %v), want %s", tc.year, got, ok, tc.want)
		}
	}
	if _, ok := LunarToGregorian(2023, 1, 1); ok {
		t.Fatal("expected out-of-range lunar year to return false")
	}
}
