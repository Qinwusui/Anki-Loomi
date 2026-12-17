package bot

import (
	"regexp"
	"strconv"
	"strings"
	"time"

	"com.anki.loomi/server/internal/analysis"
)

var ledgerDate = regexp.MustCompile(datePattern)

// Relative dates outside the local parser (such as last Friday) can be resolved by the provider.
var dayReference = regexp.MustCompile(datePattern + `|今天|昨日|昨天|前天|今日|上周|上个月|上月|本周|这周|星期|周[一二三四五六日天]|[0-9]+[月日号]|[0-9]+天前`)
var ledgerClock = regexp.MustCompile(clockPattern)
var dateSeparators = strings.NewReplacer("/", "-", ".", "-", "年", "-", "月", "-", "日", "")

// ledgerStamp combines a supplied day with the draft's local wall clock.
// A provider's date alone must never reset seconds to midnight.
func ledgerStamp(original int64, now time.Time, text, date, clock string) int64 {
	base := time.Unix(original, 0).In(analysis.Beijing)
	day := base
	// Honor the user's day even if a model incorrectly returned today's date.
	switch {
	case ledgerDate.MatchString(text):
		date = dateSeparators.Replace(ledgerDate.FindString(text))
	case contains(text, "昨天", "昨日"):
		date = now.AddDate(0, 0, -1).Format(time.DateOnly)
	case contains(text, "前天"):
		date = now.AddDate(0, 0, -2).Format(time.DateOnly)
	case contains(text, "今天", "今日"):
		date = now.Format(time.DateOnly)
	}
	if parsed, err := time.ParseInLocation("2006-1-2", date, analysis.Beijing); err == nil && !parsed.After(now) {
		day = parsed
	}
	if explicit := ledgerClock.FindString(text); explicit != "" {
		clock = explicit
	}
	if parsed, ok := parseLedgerClock(clock); ok {
		base = parsed
	}
	return time.Date(day.Year(), day.Month(), day.Day(), base.Hour(), base.Minute(), base.Second(), 0, analysis.Beijing).Unix()
}

// parseLedgerClock accepts the same complete time tokens excluded from amount parsing.
// A missing minute or second means zero only when an hour was supplied.
func parseLedgerClock(raw string) (time.Time, bool) {
	parts := ledgerClock.FindStringSubmatch(raw)
	if parts == nil || parts[0] != raw {
		return time.Time{}, false
	}
	hour, err := strconv.Atoi(parts[2])
	if err != nil || hour > 23 {
		return time.Time{}, false
	}
	if hour < 12 && (parts[1] == "下午" || parts[1] == "晚上" || (parts[1] == "中午" && hour < 6)) {
		hour += 12
	} else if hour == 12 && (parts[1] == "凌晨" || parts[1] == "晚上") {
		hour = 0
	}
	minute, second := parts[3]+parts[5], parts[4]+parts[6]
	if strings.HasSuffix(raw, "半") {
		minute = "30"
	}
	number := func(v string) (int, error) { return strconv.Atoi("0" + v) }
	m, err := number(minute)
	if err != nil || m > 59 {
		return time.Time{}, false
	}
	sec, err := number(second)
	if err != nil || sec > 59 {
		return time.Time{}, false
	}
	return time.Date(2000, 1, 1, hour, m, sec, 0, time.UTC), true
}

var price = regexp.MustCompile(`[￥¥]?[0-9]+(?:\.[0-9]+)?\s*(?:元|块钱|块)?`)
var commandWords = regexp.MustCompile(`^(?:今天|今日|昨日|昨天|前天|个人账户|共同账户|记一笔|帮我记|记账|支出|消费了|花了|付了|收入|\s)+|(?:花了|付了|消费了)$`)

// fillLedgerNote recovers a short merchant or purpose from a single typed
// amount when the model omits it. Never copy OCR, rewrites or a batch into a note.
func fillLedgerNote(d *Draft, q Request, text string) {
	if d.Kind != "ledger" || q.Action == "rewrite" || len(d.Entries) != 1 || d.Entries[0].Note != "" || q.OCR != "" || len(q.Images) > 0 {
		return
	}
	clean := dateOrTime.ReplaceAllString(text, " ")
	if len(price.FindAllString(clean, 2)) != 1 || strings.ContainsAny(clean, "\r\n") {
		return
	}
	clean = strings.TrimSpace(price.ReplaceAllString(clean, " "))
	clean = strings.Trim(commandWords.ReplaceAllString(clean, ""), " ，,。；;、")
	if len([]rune(clean)) <= 64 {
		d.Entries[0].Note = clean
	}
}
