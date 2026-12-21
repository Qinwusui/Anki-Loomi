package bot

import (
	"strings"
	"unicode/utf8"
)

// LedgerFilter uses an exclusive end. Android resolves local calendar boundaries,
// including DST, before transmitting a bounded interval in seconds.
type LedgerFilter struct {
	Start    int64  `json:"start"`
	End      int64  `json:"end"`
	Merchant string `json:"merchant"`
	Scope    string `json:"scope"`
	Zone     string `json:"zone"`
}

func (f LedgerFilter) valid() bool {
	if f.Start <= 0 || f.End <= f.Start || f.End > 253402300799 || f.End-f.Start > 367*86400 ||
		utf8.RuneCountInString(f.Merchant) > 80 || len(f.Zone) > 80 || strings.ContainsAny(f.Zone, ".\\") {
		return false
	}
	switch f.Scope {
	case "mine", "shared", "partner", "personal", "all":
		return true
	default:
		return false
	}
}

// PrivateAction identifies operations restricted to the non-publishing endpoint.
// Confirm and cancel remain common to both versions.
func (q Request) PrivateAction() bool {
	switch q.Action {
	case "stage", "revise", "read", "consult", "share":
		return true
	default:
		return false
	}
}
