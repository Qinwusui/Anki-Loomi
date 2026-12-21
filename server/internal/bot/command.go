// Package bot describes explicit chat commands. Generated values are proposals,
// never instructions to modify a ledger or replace a running decision.
package bot

import (
	"context"
	"errors"
	"regexp"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// ErrNoAccount tells callers to open the ledger without mistaking the response for an old server.
var ErrNoAccount = errors.New("no_writable_account")

// Resolve identifies explicit receipt uploads independently of the public caption.
func (q Request) Resolve() (Intent, string, string) {
	k, b, t := Route(q.Text, q.Bot)
	if (len(q.Images) > 0 || q.OCR != "") && q.Bot == "zhang" {
		return Ledger, "zhang", t
	}
	return k, b, t
}

// Request identifies one operation. Clients reuse ID only to recover a lost reply.
type Request struct {
	Couple string   `json:"couple"`
	ID     string   `json:"id"`
	Action string   `json:"action"`
	Bot    string   `json:"bot"`
	Text   string   `json:"text"`
	Images []string `json:"images"`
	OCR    string   `json:"ocr"`
	Draft  *Draft   `json:"draft"`
	// Optional fields stay out of legacy request fingerprints.
	Filter  *LedgerFilter `json:"filter,omitempty"`
	Consent bool          `json:"consent,omitempty"`
	Source  string        `json:"source,omitempty"`
}

// Entry deliberately omits transfers, receipt IDs and other cross-account edits.
type Entry struct {
	AccountID string `json:"account_id"`
	Amount    int64  `json:"amount_cents"`
	Type      string `json:"type"`
	Category  string `json:"category"`
	Note      string `json:"note"`
	Occurred  int64  `json:"occurred_at"`
}

// Draft is projected only to the authenticated owner. Replace requires a second confirmation.
type Draft struct {
	ID      string   `json:"id"`
	Version int      `json:"version"`
	Kind    string   `json:"kind"`
	Entries []Entry  `json:"entries,omitempty"`
	Title   string   `json:"title,omitempty"`
	Options []string `json:"options,omitempty"`
	Replace bool     `json:"replace"`
}

// Account represents a writable account at the time of the response.
type Account struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Pool     string `json:"pool_type"`
	Currency string `json:"currency"`
}

// Result is the private HTTP response, never a WebSocket payload.
type Result struct {
	Bot      string    `json:"bot"`
	Status   string    `json:"status"`
	Answer   string    `json:"answer,omitempty"`
	Accounts []Account `json:"accounts,omitempty"`
	Draft    *Draft    `json:"draft,omitempty"`
}

// Events exposes only committed public rows to the server broadcaster.
type Events struct {
	Pair              store.Pair
	Messages          store.Rows
	Finance, Decision bool
}

// Generate receives a narrow, filtered prompt without write credentials.
type Generate func(context.Context, string, []string) (string, error)

// Intent is decided by explicit user input. Model output cannot grant additional access.
type Intent int

const (
	Answer Intent = iota
	Duration
	Anniversary
	Wishes
	Decisions
	Balance
	Ledger
	Decision
	Advice
	Memoir
)

func contains(s string, words ...string) bool {
	for _, w := range words {
		if strings.Contains(s, w) {
			return true
		}
	}
	return false
}

// Route selects one handler, including handoffs for commands addressed to a different bot.
func Route(text, requested string) (Intent, string, string) {
	text = strings.TrimSpace(strings.NewReplacer("／", "/", "＠", "@").Replace(text))
	for _, name := range []string{"@小屿", "@小账", "@小选", "@小记"} {
		text = strings.TrimSpace(strings.TrimPrefix(text, name))
	}
	for _, cmd := range []struct {
		word   string
		intent Intent
		bot    string
	}{
		{"/记账", Ledger, "zhang"}, {"/决定", Decision, "xuan"}, {"/在一起多久", Duration, "yu"}, {"/建议", Advice, "yu"},
	} {
		if s, ok := strings.CutPrefix(text, cmd.word); ok {
			return cmd.intent, cmd.bot, strings.TrimSpace(s)
		}
	}
	text = strings.TrimSpace(strings.TrimPrefix(text, "/问"))
	switch {
	case contains(text, "在一起多久", "在一起多少年", "恋爱天数", "相恋日", "相恋多久", "相恋几天", "恋爱几天", "谈了多久", "在一起多长", "恋爱多久", "在一起多少天", "在一起几天", "在一起了多久", "相爱多久", "相恋多少天", "恋爱多少天", "在一起第几天", "在一起多长时间"):
		return Duration, "yu", text
	case contains(text, "查账", "花了多少", "支出多少", "花费多少", "余额", "收入多少", "消费多少", "记了多少", "记了几笔", "花了几块", "账单统计", "账本统计"):
		return Balance, "zhang", text
	case contains(text, "记一笔", "帮我记", "记个账", "记账", "入账", "报销", "记一下") || (requested == "zhang" || contains(text, "花了", "付了", "消费了")) && amount.MatchString(text):
		return Ledger, "zhang", text
	case contains(text, "账单", "账本", "账目", "收支", "总收入", "总支出", "开销", "支出明细", "消费记录"):
		return Balance, "zhang", text
	case contains(text, "发起决定", "发起一起决定", "创建决定", "发起一个决定", "发起一个一起决定", "发起投票", "发起个决定", "做个决定", "发起选择", "帮我决定") || requested == "xuan" && contains(text, "还是", "发起", "创建"):
		return Decision, "xuan", text
	case contains(text, "上次决定", "上次的决定", "已选", "最终选择", "确认的决定", "决定过", "决定了什么", "以前的决定", "决定历史"):
		return Decisions, "xuan", text
	case contains(text, "回忆录", "回忆我们", "回顾最近"):
		return Memoir, "ji", text
	case contains(text, "纪念日", "周年", "下次见面"):
		return Anniversary, "ji", text
	case contains(text, "心愿", "愿望清单"):
		return Wishes, "yu", text
	case contains(text, "相处", "磨合", "画像", "沟通", "感情建议"):
		return Advice, "yu", text
	case contains(text, "怎么选", "选哪个", "选什么"):
		return Answer, "xuan", text
	}
	if requested == "" {
		requested = "yu"
	}
	return Answer, requested, text
}

// Validate bounds private inputs separately from the public command text.
func (q Request) Validate() error {
	if q.Couple == "" {
		return store.Bad
	}
	if _, err := uuid.Parse(q.ID); err != nil || len(q.ID) != 36 {
		return store.Bad
	}
	if q.Bot != "" && q.Bot != "yu" && q.Bot != "zhang" && q.Bot != "xuan" && q.Bot != "ji" {
		return store.Bad
	}
	if len(q.Images) > 4 || utf8.RuneCountInString(q.OCR) > 4000 || utf8.RuneCountInString(q.Text) > 1800 {
		return store.Bad
	}
	if q.Action != "consult" && q.Consent || q.Action != "share" && q.Source != "" || q.Action != "read" && q.Filter != nil {
		return store.Bad
	}
	if q.PrivateAction() && (len(q.Images) > 0 || q.OCR != "") {
		return store.Bad
	}
	switch q.Action {
	case "read":
		if q.Draft != nil || (q.Filter == nil) == (strings.TrimSpace(q.Text) == "") {
			return store.Bad
		}
		if q.Filter != nil && !q.Filter.valid() {
			return store.Bad
		}
	case "consult":
		if q.Draft != nil || !q.Consent || strings.TrimSpace(q.Text) == "" {
			return store.Bad
		}
	case "share":
		if _, err := uuid.Parse(q.Source); err != nil || len(q.Source) != 36 || q.Text != "" || q.Draft != nil {
			return store.Bad
		}
	case "ask":
		if strings.TrimSpace(q.Text) == "" || q.Draft != nil {
			return store.Bad
		}
		if k, _, _ := q.Resolve(); k != Ledger && (len(q.Images) != 0 || q.OCR != "") {
			return store.Bad
		}
	case "stage", "revise", "rewrite", "confirm", "cancel":
		if q.Action == "stage" && (q.Text != "" || q.Draft == nil || q.Draft.ID != "" || q.Draft.Version != 0 || q.Draft.Replace) {
			return store.Bad
		}
		if q.Draft == nil || (q.Action != "stage" && q.Draft.ID == "") || len(q.Images) > 0 || q.OCR != "" || len(q.Draft.Options) > 8 || len(q.Draft.Entries) > 12 || len(q.Draft.Title) > 192 {
			return store.Bad
		}
		for _, v := range q.Draft.Options {
			if len(v) > 96 {
				return store.Bad
			}
		}
		for _, e := range q.Draft.Entries {
			if len(e.Category) > 128 || len(e.Note) > 800 || len(e.AccountID) > 64 || len(e.Type) > 10 {
				return store.Bad
			}
		}
	default:
		return store.Bad
	}
	return nil
}

var amount = regexp.MustCompile(`(?:^|[^0-9.])([0-9]{1,9})(?:\.([0-9]{1,2}))?(?:元|块|$|[^0-9./:-])`)
