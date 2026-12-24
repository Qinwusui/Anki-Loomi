package sqlite

import (
	"testing"

	"com.anki.loomi/server/internal/config"
)

func TestFestivalThemePersistence(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()

	def, err := d.LoadFestivalTheme(ctx)
	must(t, err)
	if len(def.Festivals) != 1 || def.Festivals[0].ID != "christmas" || def.Festivals[0].Mode != config.FestivalModeAuto {
		t.Fatalf("unexpected default festival theme: %+v", def)
	}

	custom := config.FestivalConfig{
		Version: 1,
		Festivals: []config.FestivalRule{
			{
				ID:         "christmas",
				Name:       " 圣诞节 ",
				Mode:       config.FestivalModeForceOn,
				Month:      12,
				Day:        25,
				DaysBefore: 4,
				DaysAfter:  2,
				StartDate:  "2026-12-20",
				EndDate:    "2026-12-30",
			},
		},
	}
	must(t, d.SaveFestivalTheme(ctx, custom))

	loaded, err := d.LoadFestivalTheme(ctx)
	must(t, err)
	got := loaded.Festivals[0]
	if got.Name != "圣诞节" || got.Mode != config.FestivalModeForceOn || got.DaysBefore != 4 || got.DaysAfter != 2 ||
		got.StartDate != "2026-12-20" || got.EndDate != "2026-12-30" || loaded.UpdatedAt <= 0 {
		t.Fatalf("round-tripped festival theme mismatch: %+v", loaded)
	}

	invalid := config.DefaultFestivalConfig()
	invalid.Festivals[0].Mode = "unknown"
	if err := d.SaveFestivalTheme(ctx, invalid); err == nil {
		t.Fatal("expected invalid festival theme to be rejected")
	}
}
