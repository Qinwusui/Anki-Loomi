package bot

import (
	"context"
	"testing"
	"time"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/analysis"
)

// Routing never treats a model suggestion as authority to write.
func TestBotHandoff(t *testing.T) {
	for _, tc := range []struct {
		q, from, to string
		k           Intent
	}{
		{"／记账 奶茶12.50", "yu", "zhang", Ledger}, {"@小账 发起一起决定 晚餐", "zhang", "xuan", Decision},
		{"@小记 我们在一起多久了", "ji", "yu", Duration}, {"/问 我们本月花了多少", "yu", "zhang", Balance},
		{"/问 下一个纪念日", "yu", "ji", Anniversary}, {"/建议", "yu", "yu", Advice},
		{"@小屿 一起完成的心愿", "yu", "yu", Wishes},
	} {
		k, b, _ := Route(tc.q, tc.from)
		if k != tc.k || b != tc.to {
			t.Fatalf("%s -> %d %s", tc.q, k, b)
		}
	}
}

func TestBotDates(t *testing.T) {
	date := func(s string) time.Time {
		d, e := time.ParseInLocation(time.DateOnly, s, analysis.Beijing)
		if e != nil {
			t.Fatal(e)
		}
		return d
	}
	for _, tc := range []struct {
		today    string
		m, d     int
		expected string
	}{
		{"2026-01-01", 1, 1, "2026-02-17"},
		{"2026-03-01", 8, 15, "2026-09-25"},
		{"2025-06-01", 8, 15, "2025-10-06"},
		{"2026-02-10", 12, 29, "2026-02-16"},
		{"2026-09-25", 8, 15, "2026-09-25"},
	} {
		got := NextDate(date(tc.today), true, "", tc.m, tc.d)
		if !got.Equal(date(tc.expected)) {
			t.Errorf("got %v, want %s", got, tc.expected)
		}
	}
	if got := NextDate(date("2025-06-01"), false, "2024-02-29", 0, 0); !got.Equal(date("2028-02-29")) {
		t.Error(got)
	}
}

func TestBotProposals(t *testing.T) {
	now := time.Now()
	accounts := []Account{{ID: "one", Pool: "personal", Name: "我的"}, {ID: "two", Pool: "shared", Name: "一起"}}
	q := Request{Action: "ask", Text: "/记账 昨天共同午饭 28.06 元"}
	draft, err := Propose(t.Context(), q, accounts, now, nil, aisafe.Text)
	if err != nil || len(draft.Entries) != 1 || draft.Entries[0].Amount != 2806 || draft.Entries[0].AccountID != "two" {
		t.Fatal(draft, err)
	}
	model := func(context.Context, string, []string) (string, error) {
		return `{"items":[{"type":"expense","cents":4000,"category":"餐饮","date":"2026-03-01"}]}`, nil
	}
	draft, err = Propose(t.Context(), Request{Action: "rewrite", Text: "改成40元", Draft: draft}, accounts, now, model, aisafe.Text)
	if err != nil || draft.Version != 2 || draft.Entries[0].Amount != 4000 || draft.Entries[0].AccountID != "two" {
		t.Fatal(draft, err)
	}
}

// TestBotDraftAccounts rejects fallback to the wrong pool, including during rewrites.
func TestBotDraftAccounts(t *testing.T) {
	personal := Account{ID: "a", Name: "现金", Pool: "personal"}
	shared := Account{ID: "s", Name: "共同卡", Pool: "shared"}
	for _, tc := range []struct {
		text     string
		accounts []Account
	}{
		{"/记账 共同午餐68元", []Account{personal}},
		{"/记账 个人午餐68元", []Account{shared}},
		{"/记账 我的账户午餐68元", []Account{shared}},
		{"/记账 共享账户午餐68元", []Account{personal}},
		{"/记账 个人和共同午餐68元", []Account{personal, shared}},
		{"/记账 共同午餐68元", []Account{shared, {ID: "s2", Name: "饭卡", Pool: "shared"}}},
	} {
		d, err := Propose(t.Context(), Request{Action: "ask", Text: tc.text}, tc.accounts, time.Now(), nil, aisafe.Text)
		if err != nil || len(d.Entries) != 1 || d.Entries[0].AccountID != "" || d.Entries[0].Amount != 6800 {
			t.Errorf("expected manual selection for %s: %+v %v", tc.text, d, err)
		}
	}
	previous := &Draft{Kind: "ledger", Entries: []Entry{{AccountID: "a", Amount: 100}}}
	d, err := Propose(t.Context(), Request{Action: "rewrite", Text: "改成共同68元", Draft: previous}, []Account{personal}, time.Now(), nil, aisafe.Text)
	if err != nil || d.Entries[0].AccountID != "" {
		t.Fatal("rewrite kept personal account", d, err)
	}
}

// TestBotDraftAmounts requires an editable row per amount and no guessed totals.
func TestBotDraftAmounts(t *testing.T) {
	accounts := []Account{{ID: "a", Name: "现金", Pool: "personal"}}
	for _, text := range []string{"12、34元", "12元和34元", "12.50,34.60元"} {
		for _, model := range []Generate{nil, func(context.Context, string, []string) (string, error) {
			return `{"items":[{"type":"expense","cents":1200,"category":"餐饮"}]}`, nil
		}, func(context.Context, string, []string) (string, error) {
			return `{"items":[{"type":"expense","cents":1200,"category":"餐饮"},{"type":"expense","cents":1200,"category":"餐饮"}]}`, nil
		}} {
			d, err := Propose(t.Context(), Request{Action: "ask", Text: "/记账 早餐和午餐 " + text}, accounts, time.Now(), model, aisafe.Text)
			if err != nil || len(d.Entries) != 2 || d.Entries[0].Amount != 0 || d.Entries[1].Amount != 0 {
				t.Errorf("ambiguous %s: %+v %v", text, d, err)
			}
		}
	}
}
