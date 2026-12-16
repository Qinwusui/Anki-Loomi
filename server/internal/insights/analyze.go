// Package insights aggregates a single authorized ledger scope without exposing raw records.
package insights

import (
	"errors"
	"math"
	"sort"
	"strings"
	"time"
)

var (
	// ErrInvalidData indicates an invalid month, currency, type or unrepresentable sum.
	ErrInvalidData = errors.New("invalid ledger data")
	// ErrNoData means the selected month has no ordinary income or expense.
	ErrNoData = errors.New("no transactions to analyze")
	// ErrTooManyDetails tells the caller to offer the summary-only path.
	ErrTooManyDetails = errors.New("too many details")
)

// Entry is a scoped input. Mine is used locally for the signed split and never serialized.
type Entry struct {
	Date                     time.Time
	Currency, Kind, Category string
	Cents                    int64
	Mine                     bool `json:"-"`
}

// Summary is safe to persist only when Details is empty.
type Summary struct {
	Month        string   `json:"month"`             // Beijing calendar month
	Days         int      `json:"days"`              // elapsed calendar days including today
	PreviousDays int      `json:"previous_days"`     // clipped to previous month length
	Current      bool     `json:"current"`           // enables projection
	Shared       bool     `json:"shared"`            // enables split estimate
	Totals       []Total  `json:"totals"`            // never mix currencies
	Details      []Detail `json:"details,omitempty"` // one request only
}

// Detail is the complete allowlist for a single opt-in transaction.
type Detail struct {
	Date     string `json:"date"` // date only, Beijing time
	Currency string `json:"currency"`
	Kind     string `json:"kind"`     // income or expense
	Category string `json:"category"` // normalized
	Cents    int64  `json:"cents"`
}

// Total reports one currency in cents. Excluded flows do not affect any derived amount.
type Total struct {
	Currency        string     `json:"currency"`
	Income          int64      `json:"income"`
	Expense         int64      `json:"expense"`
	Balance         int64      `json:"balance"`  // income minus expenses
	Previous        int64      `json:"previous"` // previous expenses
	PreviousIncome  int64      `json:"previous_income"`
	PreviousBalance int64      `json:"previous_balance"`
	Forecast        int64      `json:"forecast"` // full-month expenses at today's pace
	Split           int64      `json:"split"`    // estimated receivable, negative for payable
	Transfer        int64      `json:"transfer"`
	Opening         int64      `json:"opening"`
	Settlement      int64      `json:"settlement"`
	Categories      []Category `json:"categories"` // expense breakdown
}

// Category compares expense frequency and average purchase cost, rounded to cents.
type Category struct {
	Category        string `json:"category"`
	Count           int64  `json:"count"`
	Expense         int64  `json:"expense"`
	Average         int64  `json:"average"`
	PreviousCount   int64  `json:"previous_count"`
	Previous        int64  `json:"previous"`
	PreviousAverage int64  `json:"previous_average"`
	Driver          string `json:"driver"` // main contributor to the change
	LargeCount      int    `json:"large_count"`
	LargeCents      int64  `json:"large_cents"` // aggregate, no transaction identifiers
}

// bucket holds transient data for exact per-currency medians.
type bucket struct {
	Total
	categories map[string]*Category
	expenses   []purchase
}

// purchase associates a price with its anonymized category until the median is known.
type purchase struct {
	amount   int64
	category *Category
}

// Analyze compares a Beijing month with the previous month; current periods end at the same local time.
func Analyze(rows []Entry, month string, now time.Time, shared, details bool) (Summary, error) {
	zone := time.FixedZone("UTC+8", 8*3600)
	now = now.In(zone)
	start, err := time.ParseInLocation("2006-01", month, zone)
	if err != nil || start.After(now) || start.Year() < 1 {
		return Summary{}, ErrInvalidData
	}
	before, end := start.AddDate(0, -1, 0), start.AddDate(0, 1, 0)
	length := end.AddDate(0, 0, -1).Day()
	s := Summary{Month: month, Days: length, PreviousDays: start.AddDate(0, 0, -1).Day(), Current: now.Before(end), Shared: shared}
	prevEnd := start
	if s.Current {
		s.Days = now.Day()
		if now.Day() <= s.PreviousDays {
			s.PreviousDays = now.Day()
			prevEnd = now.AddDate(0, -1, 0).Add(time.Nanosecond)
		}
	}
	byCurrency := make(map[string]*bucket)
	active := false
	for _, e := range rows {
		previous := e.Date.Before(start)
		if e.Date.Before(before) || !e.Date.Before(end) || e.Date.After(now) || (previous && !e.Date.Before(prevEnd)) {
			continue
		}
		e.Currency = strings.ToUpper(e.Currency)
		if len(e.Currency) != 3 || strings.Trim(e.Currency, "ABCDEFGHIJKLMNOPQRSTUVWXYZ") != "" || e.Cents <= 0 {
			return Summary{}, ErrInvalidData
		}
		b := byCurrency[e.Currency]
		if b == nil {
			b = &bucket{Total: Total{Currency: e.Currency}, categories: make(map[string]*Category)}
			byCurrency[e.Currency] = b
		}
		ordinary, err := b.record(e, previous, shared)
		if err != nil {
			return Summary{}, err
		}
		if previous || !ordinary {
			continue
		}
		active = true
		if details {
			if len(s.Details) >= 200 {
				return Summary{}, ErrTooManyDetails
			}
			s.Details = append(s.Details, Detail{e.Date.In(zone).Format(time.DateOnly), e.Currency, e.Kind, safeCategory(e.Category), e.Cents})
		}
	}
	if !active {
		return Summary{}, ErrNoData
	}
	for _, b := range byCurrency {
		if b.Expense == 0 && b.Income == 0 && b.Previous == 0 && b.PreviousIncome == 0 && b.Transfer == 0 && b.Opening == 0 && b.Settlement == 0 {
			continue
		}
		if err := b.finish(int64(s.Days), int64(length)); err != nil {
			return Summary{}, err
		}
		s.Totals = append(s.Totals, b.Total)
	}
	sort.Slice(s.Totals, func(i, j int) bool { return s.Totals[i].Currency < s.Totals[j].Currency })
	return s, nil
}

// safeCategory never passes a free-form label or even a partial match to the provider.
func safeCategory(raw string) string {
	switch c := strings.TrimSpace(raw); c {
	case "餐饮", "交通", "礼物", "约会", "日用", "工资", "奖金", "购物", "医疗", "住房", "娱乐", "教育", "旅行", "通讯", "水电", "食品", "运动", "宠物", "服饰":
		return c
	}
	return "其他"
}

// add checks positive input before accumulation; category subtotals inherit this bound.
func add(dst *int64, cents int64) error {
	if *dst > math.MaxInt64-cents {
		return ErrInvalidData
	}
	*dst += cents
	return nil
}

// record routes one row, returning whether it is eligible for the detail preview.
func (b *bucket) record(e Entry, previous, shared bool) (bool, error) {
	switch e.Kind {
	case "transfer":
		if previous {
			return false, nil
		}
		return false, add(&b.Transfer, e.Cents)
	case "income", "expense":
	default:
		return false, ErrInvalidData
	}
	switch strings.TrimSpace(e.Category) {
	case "opening", "分摊结清":
		if previous {
			return false, nil
		}
		if strings.TrimSpace(e.Category) == "opening" {
			return false, add(&b.Opening, e.Cents)
		}
		return false, add(&b.Settlement, e.Cents)
	}
	if e.Kind == "income" {
		if previous {
			return true, add(&b.PreviousIncome, e.Cents)
		}
		return true, add(&b.Income, e.Cents)
	}
	label := safeCategory(e.Category)
	c := b.categories[label]
	if c == nil {
		c = &Category{Category: label}
		b.categories[label] = c
	}
	if previous {
		if err := add(&b.Previous, e.Cents); err != nil {
			return false, err
		}
		c.PreviousCount++
		c.Previous += e.Cents
		return true, nil
	}
	if err := add(&b.Expense, e.Cents); err != nil {
		return false, err
	}
	c.Count++
	c.Expense += e.Cents
	b.expenses = append(b.expenses, purchase{e.Cents, c})
	if shared {
		if e.Mine {
			b.Split += e.Cents
		} else {
			b.Split -= e.Cents
		}
	}
	return true, nil
}

// average rounds half up without overflowing the numerator.
func average(amount, count int64) int64 {
	if count == 0 {
		return 0
	}
	return amount/count + (amount%count+count/2)/count
}

// driver compares symmetric frequency and price contributions to the net expense change.
func (c Category) driver() string {
	switch {
	case c.PreviousCount == 0:
		return "新增"
	case c.Count == 0:
		return "本期未发生"
	case c.Expense == c.Previous:
		return "支出持平"
	}
	price, oldPrice := float64(c.Expense)/float64(c.Count), float64(c.Previous)/float64(c.PreviousCount)
	frequencyEffect := float64(c.Count-c.PreviousCount) * (price + oldPrice)
	priceEffect := (price - oldPrice) * float64(c.Count+c.PreviousCount)
	if math.Abs(frequencyEffect) >= math.Abs(priceEffect) {
		if frequencyEffect > 0 {
			return "次数增加"
		}
		return "次数减少"
	}
	if priceEffect > 0 {
		return "均价上升"
	}
	return "均价下降"
}

// finish derives signed and projected amounts, then orders categories by spend.
func (b *bucket) finish(days, length int64) error {
	b.Balance = b.Income - b.Expense
	b.PreviousBalance = b.PreviousIncome - b.Previous
	b.Split /= 2 // odd cent remains with the payer, matching Android
	extra := average((b.Expense%days)*length, days)
	if b.Expense/days > (math.MaxInt64-extra)/length {
		return ErrInvalidData
	}
	b.Forecast = b.Expense/days*length + extra
	// With fewer than three observations the large-purchase signal is too weak.
	if n := len(b.expenses); n >= 3 {
		sort.Slice(b.expenses, func(i, j int) bool { return b.expenses[i].amount < b.expenses[j].amount })
		low, high := b.expenses[(n-1)/2].amount, b.expenses[n/2].amount
		// Compare against three times the median without overflowing at very large amounts.
		median2 := uint64(low) + uint64(high)
		threshold := median2 + median2/2
		for _, x := range b.expenses {
			if uint64(x.amount) > threshold {
				x.category.LargeCount++
				x.category.LargeCents += x.amount
			}
		}
	}
	b.Categories = make([]Category, 0, len(b.categories))
	for _, c := range b.categories {
		c.Average = average(c.Expense, c.Count)
		c.PreviousAverage = average(c.Previous, c.PreviousCount)
		c.Driver = c.driver()
		b.Categories = append(b.Categories, *c)
	}
	sort.Slice(b.Categories, func(i, j int) bool {
		a, c := b.Categories[i], b.Categories[j]
		if a.Expense == c.Expense {
			return a.Category < c.Category
		}
		return a.Expense > c.Expense
	})
	return nil
}
