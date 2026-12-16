package insights

import (
	"encoding/json"
	"errors"
	"math"
	"strings"
	"testing"
	"time"
)

// TestAnalyzePeriod exercises the UTC rollover, partial comparison, exclusions and signed split.
func TestAnalyzePeriod(t *testing.T) {
	now := time.Date(2026, 3, 10, 4, 0, 0, 0, time.UTC)
	rows := []Entry{
		{time.Date(2026, 2, 28, 16, 0, 0, 0, time.UTC), "CNY", "income", "工资", 20000, true},
		{now, "CNY", "expense", "餐饮", 1001, true},
		{now, "CNY", "expense", "餐饮", 2000, false},
		{now, "CNY", "income", "opening", 50000, false},
		{now, "CNY", "income", "分摊结清", 1234, true},
		{now, "CNY", "transfer", "餐饮", 4567, true},
		{now, "USD", "expense", "日用", 8, true},
		{now.Add(time.Second), "CNY", "expense", "餐饮", 666, true},
		{now.AddDate(0, -1, 0), "CNY", "income", "工资", 7000, false},
		{now.AddDate(0, -1, 0), "CNY", "expense", "餐饮", 1500, false},
		{now.AddDate(0, -1, 0).Add(time.Second), "CNY", "expense", "餐饮", 666, true},
	}
	s, err := Analyze(rows, "2026-03", now, true, false)
	if err != nil || len(s.Totals) != 2 {
		t.Fatalf("totals: %v %+v", err, s)
	}
	a, b := s.Totals[0], s.Totals[1]
	if a.Currency != "CNY" || a.Income != 20000 || a.Expense != 3001 || a.Balance != 16999 || a.Split != -499 || a.Forecast != 9303 ||
		a.Previous != 1500 || a.PreviousIncome != 7000 || a.PreviousBalance != 5500 || a.Opening != 50000 || a.Settlement != 1234 || a.Transfer != 4567 {
		t.Fatalf("wrong CNY totals: %+v", a)
	}
	if b.Currency != "USD" || b.Expense != 8 || b.Balance != -8 || b.Split != 4 {
		t.Fatalf("wrong USD totals: %+v", b)
	}
	if len(a.Categories) != 1 || a.Categories[0].Count != 2 || a.Categories[0].Average != 1501 || a.Categories[0].PreviousCount != 1 {
		t.Fatalf("category totals: %+v", a.Categories)
	}
}

// TestFullMonth compares all of leap February with January even when month lengths differ.
func TestFullMonth(t *testing.T) {
	now := time.Date(2024, 3, 31, 12, 0, 0, 0, time.UTC)
	leap := time.Date(2024, 2, 29, 15, 59, 59, 0, time.UTC)
	rows := []Entry{
		{leap, "CNY", "expense", "餐饮", 20, true},
		{leap.Add(time.Second), "CNY", "expense", "餐饮", 10, true},
		{time.Date(2024, 1, 31, 15, 59, 59, 0, time.UTC), "CNY", "expense", "餐饮", 50, true},
	}
	for _, tc := range []struct {
		month             string
		expense, previous int64
	}{
		{"2024-02", 20, 50}, {"2024-03", 10, 20},
	} {
		s, err := Analyze(rows, tc.month, now, false, false)
		if err != nil || len(s.Totals) != 1 {
			t.Fatalf("%s: %v", tc.month, err)
		}
		a := s.Totals[0]
		if a.Expense != tc.expense || a.Previous != tc.previous || a.Forecast != a.Expense || a.Split != 0 {
			t.Fatalf("%s: %+v", tc.month, a)
		}
	}
}

// TestCategoryDrivers catches confusing more transactions with higher prices or a single outlier.
func TestCategoryDrivers(t *testing.T) {
	now := time.Date(2026, 3, 10, 4, 0, 0, 0, time.UTC)
	rows := []Entry{
		{now, "CNY", "expense", "交通", 100, true},
		{now, "CNY", "expense", "交通", 100, true},
		{now, "CNY", "expense", "餐饮", 900, true},
		{now.AddDate(0, -1, 0), "CNY", "expense", "交通", 100, true},
		{now.AddDate(0, -1, 0), "CNY", "expense", "餐饮", 200, true},
	}
	s, err := Analyze(rows, "2026-03", now, false, false)
	if err != nil {
		t.Fatal(err)
	}
	cats := s.Totals[0].Categories
	if len(cats) != 2 || cats[0].Category != "餐饮" || cats[0].LargeCount != 1 || cats[0].LargeCents != 900 || cats[0].Driver != "均价上升" ||
		cats[1].Driver != "次数增加" || cats[1].LargeCount != 0 {
		t.Fatalf("unexpected breakdown: %+v", cats)
	}
}

// TestPreviewPrivacy verifies that one opt-in never carries over to a later request.
func TestPreviewPrivacy(t *testing.T) {
	now := time.Date(2026, 3, 10, 23, 0, 0, 0, time.UTC)
	rows := []Entry{
		{now, "CNY", "expense", "餐饮-张三账号", 400, true},
		{now, "CNY", "transfer", "张三", 100, true},
		{now.AddDate(0, -1, 0), "CNY", "income", "张三", 99, true},
	}
	for _, details := range []bool{false, true, false} {
		s, err := Analyze(rows, "2026-03", now, false, details)
		if err != nil {
			t.Fatal(err)
		}
		preview := s.Preview()
		if strings.Contains(preview, "张三") || !strings.Contains(preview, "其他") || strings.Contains(preview, "mine") {
			t.Fatalf("privacy leak: %s", preview)
		}
		raw, err := json.Marshal(s)
		if err != nil {
			t.Fatal(err)
		}
		if !details {
			if strings.Contains(string(raw), "details") || strings.Contains(preview, "2026-03-11") {
				t.Fatal("unexpected details")
			}
			continue
		}
		if len(s.Details) != 1 || s.Details[0].Date != "2026-03-11" || s.Details[0].Category != "其他" || !strings.Contains(preview, "2026-03-11") {
			t.Fatalf("details %+v", s.Details)
		}
	}
}

// TestAnalyzeBounds rejects unsafe amounts, unknown types, empty periods and excessive detail.
func TestAnalyzeBounds(t *testing.T) {
	now := time.Date(2026, 3, 10, 4, 0, 0, 0, time.UTC)
	e := Entry{now, "CNY", "expense", "日用", 1, true}
	many := make([]Entry, 201)
	for i := range many {
		many[i] = e
	}
	for _, tc := range []struct {
		month string
		rows  []Entry
		want  error
	}{
		{"2026-04", []Entry{e}, ErrInvalidData},
		{"2026-13", []Entry{e}, ErrInvalidData},
		{"2026-03", nil, ErrNoData},
		{"2026-03", []Entry{{now, "CNY", "income", "opening", 20, true}}, ErrNoData},
		{"2026-03", []Entry{{now, "张", "expense", "日用", 20, true}}, ErrInvalidData},
		{"2026-03", []Entry{{now, "CNY", "张三", "日用", 20, true}}, ErrInvalidData},
		{"2026-03", []Entry{e, {now, "CNY", "expense", "日用", math.MaxInt64, true}}, ErrInvalidData},
		{"2026-03", []Entry{{now, "CNY", "expense", "日用", math.MaxInt64, true}}, ErrInvalidData},
		{"2026-03", many, ErrTooManyDetails},
	} {
		if _, err := Analyze(tc.rows, tc.month, now, false, true); !errors.Is(err, tc.want) {
			t.Errorf("%s: got %v want %v", tc.month, err, tc.want)
		}
	}
	if _, err := Analyze(many, "2026-03", now, false, false); err != nil {
		t.Fatal(err)
	}
	if _, err := Analyze(many[:200], "2026-03", now, false, true); err != nil {
		t.Fatal(err)
	}
}

// TestIncomeOnlyCategoryList avoids a JSON null for clients expecting a non-null list.
func TestIncomeOnlyCategoryList(t *testing.T) {
	now := time.Date(2026, 3, 10, 0, 0, 0, 0, time.UTC)
	s, err := Analyze([]Entry{{now, "CNY", "income", "工资", 123, true}}, "2026-03", now, true, false)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := json.Marshal(s)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), `"categories":[]`) {
		t.Fatal("missing empty category list")
	}
	if !strings.Contains(s.Preview(), "发起人") {
		t.Fatal("shared split perspective is unclear")
	}
}
