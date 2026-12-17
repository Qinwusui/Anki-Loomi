package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// sealLife binds each draft to its original pair and identifier.
func (d *DB) sealLife(cid string, x life.Draft) ([]byte, error) {
	data, err := json.Marshal(x)
	if err != nil {
		return nil, err
	}
	return crypto.Seal(d.key, "life:"+cid+":"+x.ID, data)
}

// history decrypts only authorized rows. Mutations read a full draft before applying display rules.
func (d *DB) history(ctx context.Context, t *sql.Tx, s lifeSession, only string) (out []life.Draft, err error) {
	rows, err := t.QueryContext(ctx, `SELECT id,owner=?,shared,posted,payload FROM life_drafts
 WHERE couple=? AND testing=? AND (owner=? OR (testing=0 AND shared=1 AND feature NOT IN ('surprise','receipt')))
 AND (?='' OR id=?) ORDER BY created DESC,rowid DESC`, s.uid, s.cid, s.state.Testing, s.uid, only, only)
	if err != nil {
		return nil, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	out = []life.Draft{}
	for rows.Next() {
		var key string
		var owner, shared, posted bool
		var sealed []byte
		if err = rows.Scan(&key, &owner, &shared, &posted, &sealed); err != nil {
			return nil, err
		}
		data, e := crypto.Open(d.key, "life:"+s.cid+":"+key, sealed)
		if e != nil {
			return nil, e
		}
		var x life.Draft
		if err = json.Unmarshal(data, &x); err != nil {
			return nil, err
		}
		x.ID = key
		x.Owner = owner
		x.Shared = shared
		x.Posted = posted
		if !owner {
			x.Note = ""
			x.MonthlyCents = 0
			x.Favorite = false
			x.SavedCents = 0
			x.GoalCents = 0
		}
		if x.Feature == life.Daily && only == "" {
			n := 1 + (midnight(s.now)-midnight(time.Unix(x.CreatedAt, 0)))/86400
			x.Items = x.Items[:min(len(x.Items), max(1, int(n)), 30)]
		}
		out = append(out, x)
	}
	return out, rows.Err()
}

// changeLife never exposes private notes through a shared plan.
func (d *DB) changeLife(ctx context.Context, t *sql.Tx, s lifeSession, q life.Request) error {
	if q.ID == "" {
		return store.Bad
	}
	result, err := d.history(ctx, t, s, q.ID)
	if err != nil {
		return err
	}
	if len(result) != 1 || !result[0].Owner {
		return store.Forbidden
	}
	x := result[0]
	switch q.Action {
	case "delete":
		return change(ctx, t, "DELETE FROM life_drafts WHERE id=?", x.ID)
	case "share":
		if s.state.Testing || x.Feature == life.Surprise || x.Feature == life.Receipt {
			return store.Forbidden
		}
		return change(ctx, t, "UPDATE life_drafts SET shared=1 WHERE id=?", x.ID)
	case "save", "favorite":
		if q.Action == "favorite" {
			x.Favorite = q.Agree
		} else {
			if q.MonthlyCents < 0 || q.MonthlyCents > maxLifeMoney || q.GoalCents < 0 || q.SavedCents < 0 || q.GoalCents > maxLifeMoney || q.SavedCents > maxLifeMoney || utf8.RuneCountInString(q.Note) > 2000 {
				return store.Bad
			}
			x.GoalCents = q.GoalCents
			x.SavedCents = q.SavedCents
			x.Note = q.Note
			x.MonthlyCents = q.MonthlyCents
		}
		data, e := d.sealLife(s.cid, x)
		if e != nil {
			return e
		}
		return change(ctx, t, "UPDATE life_drafts SET payload=? WHERE id=?", data, x.ID)
	default:
		return store.Bad
	}
}

const maxLifeMoney = 99999999999999

// LifeEntries posts a reviewed batch exactly once. A single rejected row rolls
// back all previous inserts and balance updates, including those on shared accounts.
func (d *DB) LifeEntries(ctx context.Context, uid, key string, entries []store.Transaction) (pair store.Pair, err error) {
	if key == "" || len(entries) == 0 || len(entries) > 30 {
		return pair, store.Bad
	}
	err = d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		p, e := lookup(ctx, t, uid, now)
		if e != nil {
			return e
		}
		if p.Status != "active" {
			return store.Forbidden
		}
		pair = p
		var posted, testing bool
		if e = t.QueryRowContext(ctx, `SELECT posted,testing FROM life_drafts WHERE id=? AND owner=? AND couple=? AND feature='receipt'
   AND testing=EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id=?)`, key, uid, p.ID, uid).Scan(&posted, &testing); e != nil || posted {
			return e
		}
		ledgerScope := scope{uid: uid, cid: p.ID, t: t, now: now, write: true}
		var sharedIDs []string
		for _, x := range entries {
			if x.TxType != "income" && x.TxType != "expense" || x.AmountCents > maxLifeMoney || x.OccurredAt < 0 || utf8.RuneCountInString(x.Note) > 2000 || utf8.RuneCountInString(x.Category) > 100 {
				return store.Bad
			}
			records, err := ledgerScope.Transactions(ctx, &x)
			if err != nil {
				return err
			}
			if !testing && len(records) == 1 && records[0]["pool_type"] == "shared" {
				transaction, ok := records[0]["id"].(string)
				if !ok || transaction == "" {
					return store.Missing
				}
				sharedIDs = append(sharedIDs, transaction)

			}
		}
		// Mixed batches never include personal-account amounts, notes or receipts.
		if len(sharedIDs) > 0 {
			card, err := sharedEntryCard(ctx, t, p.ID, now, sharedIDs)
			if err != nil {
				return err
			}
			if _, err := d.SendBotCard(ctx, t, uid, p.ID, "receipt:"+key, card); err != nil {
				return err
			}
		}
		return change(ctx, t, "UPDATE life_drafts SET posted=1 WHERE id=? AND posted=0", key)
	})
	return pair, err
}
