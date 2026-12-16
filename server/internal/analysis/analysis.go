// Package analysis defines the scoped ledger review API. All amounts are integer cents.
package analysis

import (
	"com.anki.loomi/server/internal/insights"
	"context"
	"time"
)

// Generator is called outside database transactions with sanitized summaries only.
type Generator interface {
	Generate(ctx context.Context, data []insights.Summary, question string) (string, error)
}

// Request is a preview, its single-use confirmation, or a deletion.
type Request struct {
	Action     string   `json:"action"`
	Month      string   `json:"month"`
	Accounts   []string `json:"accounts"`
	Details    bool     `json:"details"`
	Token      string   `json:"token"`
	ReportID   string   `json:"report_id"`
	Question   string   `json:"question"`
	QuestionID string   `json:"question_id"`
	Combined   bool     `json:"combined"`
}

// State is always projected for the caller and the current test mode.
type State struct {
	Enabled         bool     `json:"enabled"`
	Testing         bool     `json:"testing"`
	MineAvailable   bool     `json:"mine_available"`
	SharedAvailable bool     `json:"shared_available"`
	ResetAt         int64    `json:"reset_at"`
	Message         string   `json:"message,omitempty"`
	Token           string   `json:"token,omitempty"`
	Preview         string   `json:"preview,omitempty"`
	Reports         []Report `json:"reports"`
}

// Report is a single visibility scope. Shared reports contain no private context.
type Report struct {
	ID            string           `json:"id"`
	GroupID       string           `json:"group_id"`
	Shared        bool             `json:"shared"`
	Owner         bool             `json:"owner"`
	Month         string           `json:"month"`
	CreatedAt     int64            `json:"created_at"`
	Accounts      []string         `json:"accounts"`
	Answer        string           `json:"answer"`
	Totals        []insights.Total `json:"totals"`
	Remaining     int              `json:"remaining"`
	PendingDelete bool             `json:"pending_delete"`
	RequestedByMe bool             `json:"requested_by_me"`
	Questions     []Question       `json:"questions"`
}

// Question omits author identity except for deletion rights.
type Question struct {
	ID       string `json:"id"`
	Mine     bool   `json:"mine"`
	Question string `json:"question"`
	Answer   string `json:"answer"`
}

// Beijing keeps the weekly boundary independent of device time and host zoneinfo.
var Beijing = time.FixedZone("Asia/Shanghai", 8*3600)

// Monday returns the inclusive start of the weekly allowance period.
func Monday(now time.Time) int64 {
	local := now.In(Beijing)
	return time.Date(local.Year(), local.Month(), local.Day()-(int(local.Weekday())+6)%7, 0, 0, 0, 0, Beijing).Unix()
}
