package config

import "testing"

func TestFestivalConfigValidation(t *testing.T) {
	def := DefaultFestivalConfig()
	if !def.Valid() {
		t.Fatalf("expected default festival config to be valid: %+v", def)
	}
	if len(def.Festivals) != 2 || def.Festivals[0].ID != "christmas" || def.Festivals[1].ID != "new_year" {
		t.Fatalf("expected default christmas and new_year rules, got: %+v", def.Festivals)
	}
	if ny := def.Festivals[1]; ny.Month != 1 || ny.Day != 1 || ny.DaysBefore != 3 || ny.DaysAfter != 3 || ny.Mode != FestivalModeAuto {
		t.Fatalf("unexpected default new_year rule: %+v", ny)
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
	if !merged.Valid() || len(merged.Festivals) != 2 {
		t.Fatalf("expected merged config with 2 valid rules, got: %+v", merged)
	}
	if merged.Festivals[0].ID != "christmas" || merged.Festivals[0].Mode != FestivalModeForceOn {
		t.Fatalf("existing christmas rule should be preserved: %+v", merged.Festivals[0])
	}
	if merged.Festivals[1].ID != "new_year" || merged.Festivals[1].Mode != FestivalModeAuto {
		t.Fatalf("missing new_year default should be appended: %+v", merged.Festivals[1])
	}

	disabled := FestivalConfig{
		Version: 1,
		Festivals: []FestivalRule{
			{ID: "new_year", Name: "元旦", Mode: FestivalModeOff, Month: 1, Day: 1, DaysBefore: 3, DaysAfter: 3},
			{ID: "christmas", Name: "圣诞节", Mode: FestivalModeAuto, Month: 12, Day: 25, DaysBefore: 3, DaysAfter: 3},
		},
	}
	kept := disabled.WithBuiltInDefaults()
	if len(kept.Festivals) != 2 || kept.Festivals[0].ID != "new_year" || kept.Festivals[0].Mode != FestivalModeOff {
		t.Fatalf("explicit order and off mode should be preserved without duplicates: %+v", kept)
	}
}
