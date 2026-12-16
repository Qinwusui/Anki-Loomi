package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
)

const quoteExcerptRunes = 80

var (
	quoteMediaRegex = regexp.MustCompile(`loomi://media/([A-Za-z0-9_-]+)`)
	excerptFence    = regexp.MustCompile("(?m)^\\s*(?:`{3,}|~{3,}).*$")
	excerptImage    = regexp.MustCompile(`!\[[^\]]*\]\([^)]*\)`)
	excerptLink     = regexp.MustCompile(`\[([^\]]+)\]\([^)]*\)`)
	excerptRule     = regexp.MustCompile(`(?m)^\s*(?:-{3,}|\*{3,}|_{3,})\s*$`)
	excerptHeading  = regexp.MustCompile(`(?m)^\s{0,3}#{1,6}\s+`)
	excerptQuote    = regexp.MustCompile(`(?m)^\s{0,3}>\s?`)
	excerptBullet   = regexp.MustCompile(`(?m)^\s{0,3}[-*+]\s+`)
	excerptEmphasis = regexp.MustCompile("[*_~`]")
	excerptPipe     = regexp.MustCompile(`\|`)
	excerptSpace    = regexp.MustCompile(`\s+`)
)

type postQuoteSnapshot struct {
	AuthorID string
	Title    string
	Excerpt  string
	MediaID  string
}

type transactionQuoteSnapshot struct {
	Type           string
	Category       string
	AmountCents    int64
	Currency       string
	AccountName    string
	ToAccountName  string
	OperatorID     string
	Note           string
	OccurredAt     int64
	ReceiptMediaID string
}

// plazaPostQuoteSnapshot freezes a plaza post after verifying it belongs to this couple.
// Post edits or deletion later do not change already sent chat quote cards.
func (s *scope) plazaPostQuoteSnapshot(ctx context.Context, postID string) (postQuoteSnapshot, error) {
	var author, title, body, mediaJSON sql.NullString
	e := s.t.QueryRowContext(ctx,
		"SELECT author_id,title,content_md,media_ids_json FROM plaza_posts WHERE couple_id=? AND id=?",
		s.cid, postID).Scan(&author, &title, &body, &mediaJSON)
	if errors.Is(e, sql.ErrNoRows) {
		return postQuoteSnapshot{}, store.Bad
	}
	if e != nil {
		return postQuoteSnapshot{}, e
	}
	return postQuoteSnapshot{
		AuthorID: author.String,
		Title:    strings.TrimSpace(title.String),
		Excerpt:  markdownExcerpt(body.String, quoteExcerptRunes),
		MediaID:  firstPostMediaID(mediaJSON.String, body.String),
	}, nil
}

// transactionQuoteSnapshot freezes all transaction kinds for later chat display.
func (s *scope) transactionQuoteSnapshot(ctx context.Context, txID string) (transactionQuoteSnapshot, error) {
	var out transactionQuoteSnapshot
	e := s.t.QueryRowContext(ctx, `SELECT COALESCE(t.tx_type,''),t.amount_cents,a.currency,a.name,
		COALESCE(b.name,''),COALESCE(t.category,''),COALESCE(t.note,''),t.operator_id,
		COALESCE(t.occurred_at,0),COALESCE(t.receipt_media_id,'')
		FROM finance_transactions t
		JOIN finance_accounts a ON a.id=t.account_id
		LEFT JOIN finance_accounts b ON b.id=t.to_account_id
		WHERE t.couple_id=? AND t.id=?`, s.cid, txID).Scan(
		&out.Type, &out.AmountCents, &out.Currency, &out.AccountName, &out.ToAccountName,
		&out.Category, &out.Note, &out.OperatorID, &out.OccurredAt, &out.ReceiptMediaID,
	)
	if errors.Is(e, sql.ErrNoRows) {
		return transactionQuoteSnapshot{}, store.Bad
	}
	if e != nil {
		return transactionQuoteSnapshot{}, e
	}
	out.Category = strings.TrimSpace(out.Category)
	out.Note = strings.TrimSpace(out.Note)
	return out, nil
}

// markdownExcerpt turns a post body into a bounded plain-text excerpt.
func markdownExcerpt(value string, maxRunes int) string {
	s := strings.ReplaceAll(value, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	s = excerptFence.ReplaceAllString(s, " ")
	s = excerptImage.ReplaceAllString(s, " ")
	s = excerptLink.ReplaceAllString(s, "$1")
	s = quoteMediaRegex.ReplaceAllString(s, " ")
	s = excerptRule.ReplaceAllString(s, " ")
	s = excerptHeading.ReplaceAllString(s, "")
	s = excerptQuote.ReplaceAllString(s, "")
	s = excerptBullet.ReplaceAllString(s, "")
	s = excerptEmphasis.ReplaceAllString(s, "")
	s = excerptPipe.ReplaceAllString(s, " ")
	s = strings.TrimSpace(excerptSpace.ReplaceAllString(s, " "))
	if maxRunes <= 0 {
		return ""
	}
	runes := []rune(s)
	if len(runes) <= maxRunes {
		return s
	}
	return string(runes[:maxRunes]) + "…"
}

// firstPostMediaID prefers the uploaded photo grid, then falls back to inline markdown images.
func firstPostMediaID(mediaJSON, content string) string {
	var ids []string
	if json.Unmarshal([]byte(mediaJSON), &ids) == nil {
		for _, id := range ids {
			if id = strings.TrimSpace(id); id != "" {
				return id
			}
		}
	}
	if match := quoteMediaRegex.FindStringSubmatch(content); len(match) > 1 {
		return match[1]
	}
	return ""
}
