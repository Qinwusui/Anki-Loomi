package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"github.com/google/uuid"
	"strings"
)

// A local recall can erase quote_msg_id. Preserve the exclusion bit on every
// delivery, without exposing the bot key or the original message identifier.
const messages = "SELECT (bot_key IS NOT NULL OR EXISTS(SELECT 1 FROM detached_replies WHERE message=messages.id)) AS day_excluded,bot_card,id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,media_id,quote_msg_id,recalled_at,read_at,created_at,quote_question_id,quote_question_title,quote_question_answers_json,quote_post_id,quote_post_author_id,quote_post_title,quote_post_excerpt,quote_post_media_id,quote_tx_id,quote_tx_type,quote_tx_category,quote_tx_amount_cents,quote_tx_currency,quote_tx_account_name,quote_tx_to_account_name,quote_tx_operator_id,quote_tx_note,quote_tx_occurred_at,quote_tx_receipt_media_id,attachments_json,EXISTS(SELECT 1 FROM cycle_chat_cards WHERE message_id=messages.id) AS cycle_card FROM messages WHERE couple_id=?"

// History returns a bounded page. Clients continue from the last sequence.
func (s *scope) History(ctx context.Context, after int64) (store.Rows, error) {
	// Project a shared system card as incoming for each viewer. A normal reference retains its author.
	q := strings.Replace(messages, "sender_id,client_msg_id", "CASE WHEN "+systemCard+" THEN (SELECT CASE WHEN user_a_id=? THEN user_b_id ELSE user_a_id END FROM couples WHERE id=messages.couple_id) ELSE sender_id END AS sender_id,client_msg_id", 1)
	q = strings.Replace(q, ",read_at,", ",CASE WHEN "+systemCard+" AND sender_id=? THEN bot_own_read ELSE read_at END AS read_at,", 1)
	return list(ctx, s.t, q+" AND seq>? ORDER BY seq LIMIT 100", s.uid, s.uid, s.cid, after)
}

// Send binds retries to the original author and never broadcasts a duplicate.
func (s *scope) Send(ctx context.Context, m store.Message) (store.Row, bool, error) {
	return s.send(ctx, m, "")
}

// send 复用引用快照和序号分配，attachments 仅接受当前事务根据暂存记录生成的 JSON。
func (s *scope) send(ctx context.Context, m store.Message, attachments string) (store.Row, bool, error) {
	if !s.write {
		return nil, false, store.Forbidden
	}
	if !validClient(m.ClientMsgID) {
		return nil, false, store.Bad
	}
	old, e := one(list(ctx, s.t, messages+" AND client_msg_id=?", s.cid, m.ClientMsgID))
	if e == nil {
		original, _ := old["attachments_json"].(string)
		if old["bot_card"] != nil || old["sender_id"] != s.uid || old["cycle_card"] == int64(1) || original != attachments {
			return nil, false, store.Conflict
		}
		return old, false, nil
	}
	if !errors.Is(e, store.Missing) {
		return nil, false, e
	}
	// 新消息需同时检查计划与取消记录。已提交的重试仍走上方幂等回执。
	if e := s.checkReserved(ctx, m.ClientMsgID, true); e != nil {
		return nil, false, e
	}
	switch m.MsgType {
	case "text", "markdown":
		if m.ContentMD == "" {
			return nil, false, store.Bad
		}
	case "video", "image", "voice":
		if m.MediaID == "" {
			return nil, false, store.Bad
		}
	case "sticker":
		if m.MediaID == "" && m.ContentMD == "" {
			return nil, false, store.Bad
		}
	case "quote":
		if m.QuoteMsgID == "" && m.QuoteQuestionID == "" && m.QuotePostID == "" && m.QuoteTxID == "" {
			return nil, false, store.Bad
		}
	default:
		return nil, false, store.Bad
	}
	if m.MediaID != "" && attachments == "" {
		if _, e = s.Media(ctx, m.MediaID); e != nil {
			return nil, false, e
		}
	}
	if attachments == "" || (m.MsgType != "markdown" && m.MsgType != "quote") {
		if e = s.checkInline(ctx, m.ContentMD, nil); e != nil {
			return nil, false, e
		}
	}
	sources := 0
	for _, id := range []string{m.QuoteMsgID, m.QuoteQuestionID, m.QuotePostID, m.QuoteTxID} {
		if id != "" {
			sources++
		}
	}
	if sources > 1 {
		return nil, false, store.Bad
	}
	if m.QuoteMsgID != "" {
		var x int
		if e = s.t.QueryRowContext(ctx, "SELECT 1 FROM messages WHERE couple_id=? AND id=? AND recalled_at IS NULL", s.cid, m.QuoteMsgID).Scan(&x); e != nil {
			return nil, false, e
		}
	}
	var questionTitle, questionAnswers string
	if m.QuoteQuestionID != "" {
		questionTitle, questionAnswers, e = s.quoteQuestionSnapshot(ctx, m.QuoteQuestionID)
		if e != nil {
			return nil, false, e
		}
	}
	var postSnap postQuoteSnapshot
	if m.QuotePostID != "" {
		postSnap, e = s.plazaPostQuoteSnapshot(ctx, m.QuotePostID)
		if e != nil {
			return nil, false, e
		}
	}
	var txSnap transactionQuoteSnapshot
	if m.QuoteTxID != "" {
		txSnap, e = s.transactionQuoteSnapshot(ctx, m.QuoteTxID)
		if e != nil {
			return nil, false, e
		}
	}
	mid := id()
	e = exec(ctx, s.t, `INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,media_id,quote_msg_id,recalled_at,read_at,created_at,quote_question_id,quote_question_title,quote_question_answers_json,quote_post_id,quote_post_author_id,quote_post_title,quote_post_excerpt,quote_post_media_id,quote_tx_id,quote_tx_type,quote_tx_category,quote_tx_amount_cents,quote_tx_currency,quote_tx_account_name,quote_tx_to_account_name,quote_tx_operator_id,quote_tx_note,quote_tx_occurred_at,quote_tx_receipt_media_id,attachments_json)
 SELECT ?,?,?,?,coalesce(max(seq),0)+1,?,?,nullif(?,''),nullif(?,''),NULL,NULL,?,nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),?,nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),?,nullif(?,''),nullif(?,'') FROM messages WHERE couple_id=?`,
		mid, s.cid, s.uid, m.ClientMsgID, m.MsgType, m.ContentMD, m.MediaID, m.QuoteMsgID, s.now,
		m.QuoteQuestionID, questionTitle, questionAnswers,
		m.QuotePostID, postSnap.AuthorID, postSnap.Title, postSnap.Excerpt, postSnap.MediaID,
		m.QuoteTxID, txSnap.Type, txSnap.Category, txSnap.AmountCents, txSnap.Currency,
		txSnap.AccountName, txSnap.ToAccountName, txSnap.OperatorID, txSnap.Note, txSnap.OccurredAt,
		txSnap.ReceiptMediaID, attachments, s.cid)
	if e != nil {
		return nil, false, e
	}
	row, e := one(list(ctx, s.t, messages+" AND id=?", s.cid, mid))
	return row, true, e
}

type quotedAnswer struct {
	AuthorID string `json:"author_id"`
	Content  string `json:"content"`
}

// quoteQuestionSnapshot freezes the question and both answers after the couple unlocks them.
// The server owns the snapshot so clients cannot forge another couple's question content.
func (s *scope) quoteQuestionSnapshot(ctx context.Context, questionID string) (string, string, error) {
	var title string
	if e := s.t.QueryRowContext(ctx, "SELECT title FROM daily_questions WHERE couple_id=? AND id=?", s.cid, questionID).Scan(&title); e != nil {
		if errors.Is(e, sql.ErrNoRows) {
			return "", "", store.Bad
		}
		return "", "", e
	}
	rows, e := list(ctx, s.t,
		"SELECT author_id,content FROM daily_answers WHERE couple_id=? AND question_id=? ORDER BY created_at,author_id",
		s.cid, questionID)
	if e != nil {
		return "", "", e
	}
	answers := make([]quotedAnswer, 0, len(rows))
	seen := make(map[string]bool, len(rows))
	for _, row := range rows {
		author, _ := row["author_id"].(string)
		content, _ := row["content"].(string)
		if author == "" || seen[author] {
			continue
		}
		seen[author] = true
		answers = append(answers, quotedAnswer{AuthorID: author, Content: content})
	}
	if len(answers) < 2 {
		return "", "", store.Bad
	}
	encoded, e := json.Marshal(answers)
	if e != nil {
		return "", "", e
	}
	return title, string(encoded), nil
}

// Recall 清除引用和文字，数据库触发器在同一事务内清除相应的日历卡片。
func (s *scope) Recall(ctx context.Context, mid string) error {
	if !s.write {
		return store.Forbidden
	}
	return change(ctx, s.t, "UPDATE messages SET recalled_at=?,bot_card=NULL,content_md='',media_id=NULL,attachments_json=NULL,quote_msg_id=NULL,quote_question_id=NULL,quote_question_title=NULL,quote_question_answers_json=NULL,quote_post_id=NULL,quote_post_author_id=NULL,quote_post_title=NULL,quote_post_excerpt=NULL,quote_post_media_id=NULL,quote_tx_id=NULL,quote_tx_type=NULL,quote_tx_category=NULL,quote_tx_amount_cents=NULL,quote_tx_currency=NULL,quote_tx_account_name=NULL,quote_tx_to_account_name=NULL,quote_tx_operator_id=NULL,quote_tx_note=NULL,quote_tx_occurred_at=NULL,quote_tx_receipt_media_id=NULL WHERE couple_id=? AND sender_id=? AND id=? AND recalled_at IS NULL AND NOT ("+systemCard+")", s.now, s.cid, s.uid, mid)
}
func (s *scope) Read(ctx context.Context, seq int64) error {
	if !s.write {
		return store.Forbidden
	}
	if err := exec(ctx, s.t, "UPDATE messages SET bot_own_read=? WHERE couple_id=? AND sender_id=? AND seq<=? AND bot_own_read IS NULL AND "+systemCard, s.now, s.cid, s.uid, seq); err != nil {
		return err
	}
	return exec(ctx, s.t, "UPDATE messages SET read_at=? WHERE couple_id=? AND sender_id<>? AND seq<=? AND read_at IS NULL", s.now, s.cid, s.uid, seq)
}

// Media 限制旧式绑定场景，附件不得被再次设为语音、相册、账本或其他资源。
func (s *scope) Media(ctx context.Context, mid string) (store.Media, error) {
	return s.lookupAsset(ctx, mid, legacyMediaOnly)
}

func (s *scope) lookupAsset(ctx context.Context, mid, condition string) (store.Media, error) {
	var m store.Media
	e := s.t.QueryRowContext(ctx, "SELECT id,mime_type,size_bytes,storage_path,duration_sec FROM media_assets WHERE id=? AND couple_id=?"+condition, mid, s.cid).Scan(&m.ID, &m.MimeType, &m.SizeBytes, &m.StoragePath, &m.DurationSec)
	if errors.Is(e, sql.ErrNoRows) {
		e = store.Missing
	}
	return m, e
}
func (s *scope) Attach(ctx context.Context, m store.Media) error {
	if !s.write {
		return store.Forbidden
	}
	return exec(ctx, s.t, "INSERT INTO media_assets VALUES(?,?,?,?,?,?,NULL,?,?)", m.ID, s.cid, s.uid, m.MimeType, m.SizeBytes, m.StoragePath, m.DurationSec, s.now)
}

func (s *scope) MessageReactions(ctx context.Context) (store.Rows, error) {
	return list(ctx, s.t, "SELECT id,message_id,user_id,emoji,created_at FROM message_reactions WHERE couple_id=? ORDER BY created_at ASC", s.cid)
}

func (s *scope) ToggleMessageReaction(ctx context.Context, mid, emoji string) (store.Row, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if emoji == "" || len(emoji) > 32 {
		return nil, store.Bad
	}
	var recalled sql.NullInt64
	if e := s.t.QueryRowContext(ctx, "SELECT recalled_at FROM messages WHERE couple_id=? AND id=?", s.cid, mid).Scan(&recalled); e != nil {
		return nil, e
	}
	if recalled.Valid {
		return nil, store.Conflict
	}
	var existing string
	err := s.t.QueryRowContext(ctx, "SELECT id FROM message_reactions WHERE couple_id=? AND message_id=? AND user_id=? AND emoji=?", s.cid, mid, s.uid, emoji).Scan(&existing)
	if err == nil && existing != "" {
		if e := change(ctx, s.t, "DELETE FROM message_reactions WHERE id=?", existing); e != nil {
			return nil, e
		}
		return store.Row{
			"id": existing, "message_id": mid, "user_id": s.uid,
			"emoji": emoji, "created_at": s.now, "deleted": true,
		}, nil
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}
	rid := id()
	if e := exec(ctx, s.t, "INSERT INTO message_reactions VALUES(?,?,?,?,?,?)", rid, s.cid, mid, s.uid, emoji, s.now); e != nil {
		return nil, e
	}
	return store.Row{
		"id": rid, "message_id": mid, "user_id": s.uid,
		"emoji": emoji, "created_at": s.now, "deleted": false,
	}, nil
}

func (s *scope) NudgeMessage(ctx context.Context) (store.Row, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	cid, e := uuid.NewV7()
	if e != nil {
		return nil, e
	}
	mid := id()
	if e = exec(ctx, s.t, `INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,media_id,quote_msg_id,recalled_at,read_at,created_at,quote_question_id,quote_question_title,quote_question_answers_json)
 SELECT ?,?,?,?,coalesce(max(seq),0)+1,'text','[[loomi:nudge]]',NULL,NULL,NULL,NULL,?,NULL,NULL,NULL FROM messages WHERE couple_id=?`,
		mid, s.cid, s.uid, cid.String(), s.now, s.cid); e != nil {
		return nil, e
	}
	return one(list(ctx, s.t, messages+" AND id=?", s.cid, mid))
}
