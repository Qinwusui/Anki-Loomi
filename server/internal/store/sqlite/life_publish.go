package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"strings"
	"time"

	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// publishLife publishes only the model's display fields in the transaction that
// finishes its task. Source images, draft notes, savings and checklists stay private.
func (d *DB) publishLife(ctx context.Context, t *sql.Tx, uid, cid string, x life.Draft, day int) error {
	card := store.BotCard{Bot: "yu", Kind: "life", Title: x.Title, Body: x.Body}
	key := "life:" + x.ID
	switch x.Feature {
	case life.Daily:
		if day < 1 || day > len(x.Items) {
			return store.Bad
		}
		// Supersession is permanent, even when the new draft is later deleted.
		if day == 1 {
			if err := exec(ctx, t, `UPDATE life_drafts SET released_daily=0
                WHERE couple=? AND feature='daily' AND testing=0 AND released_daily>0 AND id<>?`, cid, x.ID); err != nil {
				return err
			}
		}
		card.Title = "每日一问"
		card.Body = x.Items[day-1].Title
		key += fmt.Sprintf(":%d", day)
		if err := change(ctx, t, "UPDATE life_drafts SET released_daily=? WHERE id=? AND released_daily<?", day, x.ID, day); err != nil {
			return err
		}
	case life.Review, life.Surprise, life.Memoir:
		card.Bot = "ji"
	case life.Date:
		card.Bot = "xuan"
	case life.Wish, life.Chat, life.Reflect:
		card.Bot = "yu"
	case life.Receipt:
		// A receipt is a private, mutable proposal until the user approves entries.
		return nil
	}
	if x.Feature != life.Daily {
		var body strings.Builder
		body.WriteString(card.Body)
		for _, item := range x.Items {
			fmt.Fprintf(&body, "\n\n%s", item.Title)
			if item.Cents > 0 {
				fmt.Fprintf(&body, " · %d.%02d 元", item.Cents/100, item.Cents%100)
			}
			if item.Body != "" {
				body.WriteString("\n" + item.Body)
			}
		}
		card.Body = strings.TrimSpace(body.String())
	}
	_, err := d.SendBotCard(ctx, t, uid, cid, key, card)
	return err
}

// ReleaseDaily publishes the one currently unlocked question. Legacy and test
// batches have released_daily=0 and cannot be backfilled. Skip missed days on
// recovery to avoid a notification burst, and process bounded batches.
func (d *DB) ReleaseDaily(ctx context.Context) error {
	now := midnight(d.now())
	return d.tx(ctx, func(t *sql.Tx) error {
		pending, err := list(ctx, t, `SELECT x.id,x.owner,x.couple
            FROM life_drafts x JOIN couples c ON c.id=x.couple
            WHERE x.feature='daily' AND x.testing=0 AND x.released_daily BETWEEN 1 AND 29
            AND c.status='active' AND x.created>=? AND x.created<?-86400*(x.released_daily-1)
            AND NOT EXISTS (SELECT 1 FROM finance_ai_test WHERE user_id=x.owner)
            ORDER BY x.created LIMIT 50`, now-29*86400, now)
		if err != nil {
			return err
		}
		for _, row := range pending {
			uid, _ := row["owner"].(string)
			cid, _ := row["couple"].(string)
			key, _ := row["id"].(string)
			s := lifeSession{uid: uid, cid: cid, now: d.now()}
			drafts, err := d.history(ctx, t, s, key)
			if err != nil {
				return err
			}
			if len(drafts) != 1 {
				return store.Missing
			}
			x := drafts[0]
			day := int((now-midnight(time.Unix(x.CreatedAt, 0)))/86400) + 1
			if err = d.publishLife(ctx, t, uid, cid, x, day); err != nil {
				return err
			}
		}
		return nil
	})
}
