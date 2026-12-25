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
	if len(def.Festivals) != 4 ||
		def.Festivals[0].ID != "christmas" ||
		def.Festivals[1].ID != "new_year" ||
		def.Festivals[2].ID != "valentines" ||
		def.Festivals[3].ID != "spring_festival" ||
		def.Festivals[3].Calendar != config.FestivalCalendarLunar {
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

	// 模拟仅保存了圣诞规则的旧库升级：加载时保留原圣诞设置并自动补出元旦、情人节与春节。
	loaded, err := d.LoadFestivalTheme(ctx)
	must(t, err)
	if len(loaded.Festivals) != 4 {
		t.Fatalf("expected legacy config to backfill 4 built-in festivals, got: %+v", loaded)
	}
	got := loaded.Festivals[0]
	if got.Name != "圣诞节" || got.Mode != config.FestivalModeForceOn || got.DaysBefore != 4 || got.DaysAfter != 2 ||
		got.StartDate != "2026-12-20" || got.EndDate != "2026-12-30" || loaded.UpdatedAt <= 0 {
		t.Fatalf("round-tripped festival theme mismatch: %+v", loaded)
	}
	if loaded.Festivals[1].ID != "new_year" || loaded.Festivals[2].ID != "valentines" ||
		loaded.Festivals[3].ID != "spring_festival" || loaded.Festivals[3].Calendar != config.FestivalCalendarLunar {
		t.Fatalf("expected auto-backfilled new_year/valentines/spring_festival rules, got: %+v", loaded.Festivals)
	}

	// 管理员显式关闭春节后不应被默认值覆盖。
	withOff := loaded
	withOff.Festivals[3].Mode = config.FestivalModeOff
	must(t, d.SaveFestivalTheme(ctx, withOff))
	reloaded, err := d.LoadFestivalTheme(ctx)
	must(t, err)
	if len(reloaded.Festivals) != 4 || reloaded.Festivals[3].Mode != config.FestivalModeOff || reloaded.Festivals[3].Calendar != config.FestivalCalendarLunar {
		t.Fatalf("expected explicit spring_festival off mode and lunar calendar to persist: %+v", reloaded)
	}

	invalid := config.DefaultFestivalConfig()
	invalid.Festivals[0].Mode = "unknown"
	if err := d.SaveFestivalTheme(ctx, invalid); err == nil {
		t.Fatal("expected invalid festival theme to be rejected")
	}
}
