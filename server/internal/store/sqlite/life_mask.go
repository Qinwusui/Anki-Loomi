package sqlite

import (
	"context"
	"database/sql"
	"regexp"
	"strings"

	"com.anki.loomi/server/internal/aisafe"
)

// pairMask is constructed for one transaction and never shared across relationships.
type pairMask struct{ names [2]*regexp.Regexp }

// maskForPair identifies display names without copying identifiers into prompts.
func maskForPair(ctx context.Context, t *sql.Tx, cid string) (pairMask, error) {
	var mask pairMask
	var names [2]string
	err := t.QueryRowContext(ctx, "SELECT a.nickname,b.nickname FROM couples c JOIN users a ON a.id=c.user_a_id JOIN users b ON b.id=c.user_b_id WHERE c.id=?", cid).Scan(&names[0], &names[1])
	if err != nil {
		return mask, err
	}
	for i, n := range names {
		n = strings.TrimSpace(n)
		if n == "" {
			continue
		}
		pattern := regexp.QuoteMeta(n)
		if len(n) == 1 {
			pattern = "\\b" + pattern + "\\b"
		}
		mask.names[i], err = regexp.Compile("(?i)" + pattern)
		if err != nil {
			return mask, err
		}
	}
	return mask, nil
}

// text strips contact details before substituting either member's nickname.
func (p pairMask) text(raw string) string {
	text := aisafe.Text(raw)
	for _, re := range p.names {
		if re != nil {
			text = re.ReplaceAllString(text, "[成员]")
		}
	}
	return text
}
