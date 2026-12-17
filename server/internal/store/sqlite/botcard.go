package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// Ordinary user references keep the existing sender, recall and acknowledgement rules.
const systemCard = "(bot_card IS NOT NULL AND (json_extract(bot_card,'$.kind')<>'reference' OR json_extract(bot_card,'$.bot')='zhang'))"

// SendBotCard joins the business transaction so the operation, idempotency key and notification commit together.
func (d *DB) SendBotCard(ctx context.Context, t *sql.Tx, uid, cid, key string, card store.BotCard) (store.Row, error) {
	if t == nil {
		var row store.Row
		err := d.tx(ctx, func(tx *sql.Tx) error {
			var e error
			row, e = d.SendBotCard(ctx, tx, uid, cid, key, card)
			return e
		})
		return row, err
	}
	if key == "" || card.Kind == "" {
		return nil, store.Bad
	}
	var valid bool
	if err := t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM couples WHERE id=? AND status='active' AND ? IN(user_a_id,user_b_id))", cid, uid).Scan(&valid); err != nil {
		return nil, err
	}
	if !valid {
		return nil, store.Forbidden
	}
	row, err := one(list(ctx, t, messages+" AND bot_key=?", cid, key))
	if !errors.Is(err, store.Missing) {
		return row, err
	}
	if card.Bot == "" {
		card.Bot = "ji"
	}
	data, err := json.Marshal(card)
	if err != nil {
		return nil, err
	}
	client, err := uuid.NewV7()
	if err != nil {
		return nil, err
	}
	mid := id()
	summary := "[" + card.Title + "]"
	if card.Kind == "decision" {
		summary = "我们决定好啦 · " + card.Title + "  " + card.Selected
	}
	if card.Kind == "answer" {
		summary += " " + string([]rune(card.Body)[:min(128, len([]rune(card.Body)))])
	}
	err = exec(ctx, t, `INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at,bot_card,bot_key)
 SELECT ?,?,?,?,coalesce(max(seq),0)+1,'text',?,?,?,? FROM messages WHERE couple_id=?`,
		mid, cid, uid, client.String(), summary, d.now().Unix(), string(data), key, cid)
	if err != nil {
		return nil, err
	}
	if card.Pending && card.Kind == "decision" {
		if err = exec(ctx, t, "INSERT INTO bot_reviews(mid) VALUES(?)", mid); err != nil {
			return nil, err
		}
	}
	if err = exec(ctx, t, "INSERT INTO bot_outbox VALUES(?,1)", mid); err != nil {
		return nil, err
	}
	return one(list(ctx, t, messages+" AND id=?", cid, mid))
}

// FlushBotCards uses separate projections. Late delivery must not replace the viewer's own read time.
func (d *DB) FlushBotCards(ctx context.Context, send func(store.Pair, string, string, any)) error {
	entries, err := list(ctx, d.db, `SELECT m.id,m.couple_id,m.seq,c.user_a_id,c.user_b_id,b.revision FROM bot_outbox b
 JOIN messages m ON m.id=b.mid JOIN couples c ON c.id=m.couple_id WHERE c.status='active' ORDER BY b.rowid LIMIT 100`)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		err = d.tx(ctx, func(t *sql.Tx) error {
			p := store.Pair{ID: entry["couple_id"].(string), A: entry["user_a_id"].(string), B: entry["user_b_id"].(string)}
			row, e := one(list(ctx, t, messages+" AND id=? AND recalled_at IS NULL AND EXISTS(SELECT 1 FROM couples WHERE id=? AND status='active')", p.ID, entry["id"], p.ID))
			if errors.Is(e, store.Missing) {
				return nil
			}
			if e != nil {
				return e
			}
			var card store.BotCard
			if e = json.Unmarshal([]byte(row["bot_card"].(string)), &card); e != nil {
				return e
			}
			kind := "chat.message"
			if entry["revision"] == int64(2) {
				kind = "chat.card"
			}
			if card.Kind == "reference" && card.Bot != "zhang" {
				send(p, row["sender_id"].(string), kind, row)
			} else {
				var own sql.NullInt64
				if e = t.QueryRowContext(ctx, "SELECT bot_own_read FROM messages WHERE id=?", entry["id"]).Scan(&own); e != nil {
					return e
				}
				for _, uid := range []string{p.A, p.B} {
					copyRow := store.Row{}
					for k, v := range row {
						copyRow[k] = v
					}
					peer := p.A
					if uid == p.A {
						peer = p.B
					}
					if uid == row["sender_id"] {
						copyRow["read_at"] = nil
						if own.Valid {
							copyRow["read_at"] = own.Int64
						}
					}
					copyRow["sender_id"] = peer
					send(store.Pair{ID: p.ID, A: uid, B: uid}, peer, kind, copyRow)
				}
			}
			return exec(ctx, t, "DELETE FROM bot_outbox WHERE mid=? AND revision=?", entry["id"], entry["revision"])
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// ReviewDecision claims a result exactly once. A crashed or timed-out request clears the pending state without charging again.
func (d *DB) ReviewDecision(ctx context.Context, evaluate func(context.Context, string, string) string) error {
	var mid string
	var card store.BotCard
	var fresh bool
	var mask pairMask
	err := d.tx(ctx, func(t *sql.Tx) error {
		var data string
		var started sql.NullInt64
		var active bool
		var cid string
		e := t.QueryRowContext(ctx, `SELECT mid,bot_card,started,status='active',couple_id FROM bot_reviews
 JOIN messages ON mid=messages.id JOIN couples ON couple_id=couples.id
 WHERE (started IS NULL OR started<?) AND NOT EXISTS(SELECT 1 FROM bot_outbox WHERE bot_outbox.mid=bot_reviews.mid) LIMIT 1`, d.now().Unix()-60).Scan(&mid, &data, &started, &active, &cid)
		if errors.Is(e, sql.ErrNoRows) {
			return nil
		}
		if e != nil {
			return e
		}
		if e = json.Unmarshal([]byte(data), &card); e != nil {
			return e
		}
		fresh = active && !started.Valid
		if fresh {
			mask, e = maskForPair(ctx, t, cid)
			if e != nil {
				return e
			}
		}
		return exec(ctx, t, "UPDATE bot_reviews SET started=? WHERE mid=?", d.now().Unix(), mid)
	})
	if err != nil || mid == "" {
		return err
	}
	if fresh {
		title, chosen := mask.text(card.Title), mask.text(card.Selected)
		if title != "" && chosen != "" {
			card.Body = strings.TrimSpace(mask.text(evaluate(ctx, title, chosen)))
		}
	}
	card.Pending = false
	payload, err := json.Marshal(card)
	if err != nil {
		return err
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		if e := exec(ctx, t, "UPDATE messages SET bot_card=CASE WHEN EXISTS(SELECT 1 FROM couples WHERE id=messages.couple_id AND status='active') THEN ? ELSE json_remove(bot_card,'$.pending') END WHERE id=?", string(payload), mid); e != nil {
			return e
		}
		if e := exec(ctx, t, "DELETE FROM bot_reviews WHERE mid=?", mid); e != nil {
			return e
		}
		return exec(ctx, t, "INSERT OR REPLACE INTO bot_outbox VALUES(?,2)", mid)
	})
}
