package config

import "testing"

func TestFestivalConfigValidation(t *testing.T) {
	def := DefaultFestivalConfig()
	if !def.Valid() {
		t.Fatalf("expected default festival config to be valid: %+v", def)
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
