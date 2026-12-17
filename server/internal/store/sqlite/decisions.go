package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/decision"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// readDecisions checks membership in the same transaction as the read. The first row is the only writable round.
func (d *DB) readDecisions(ctx context.Context, t *sql.Tx, uid, cid string, limit int) (pair store.Pair, round decision.Round, past []decision.Public, retErr error) {
	var latest decision.Round
	history := []decision.Public{}
	p, e := d.cardPair(ctx, t, uid, cid)
	if e != nil {
		return p, latest, nil, e
	}
	rows, e := t.QueryContext(ctx, "SELECT id,payload FROM decisions WHERE couple_id=? ORDER BY seq DESC LIMIT ?", cid, limit)
	if e != nil {
		return p, latest, nil, fmt.Errorf("read decisions: %w", e)
	}
	defer func() { retErr = errors.Join(retErr, rows.Close()) }()
	for rows.Next() {
		var key string
		var cipher []byte
		if e = rows.Scan(&key, &cipher); e != nil {
			return p, latest, nil, fmt.Errorf("read round: %w", e)
		}
		raw, err := crypto.Open(d.key, "decision:"+cid+":"+key, cipher)
		if err != nil {
			return p, latest, nil, fmt.Errorf("open decision: %w", err)
		}
		var r decision.Round
		if err = json.Unmarshal(raw, &r); err != nil {
			return p, latest, nil, fmt.Errorf("decode decision: %w", err)
		}
		if latest.ID == "" {
			latest = r
		}
		if r.Done {
			history = append(history, r.Public)
		}
	}
	return p, latest, history, rows.Err()
}

func participant(p store.Pair, uid string) int {
	if p.A == uid {
		return 0
	}
	return 1
}

// Decisions returns the caller's own form and public summaries only.
func (d *DB) Decisions(ctx context.Context, uid, cid string) (decision.Result, error) {
	result := decision.Result{AutoCard: true}
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, r, h, e := d.readDecisions(ctx, t, uid, cid, 101)
		if e != nil {
			return e
		}
		if r.ID != "" {
			v := r.For(participant(p, uid))
			result.Current = &v
		}
		result.History = h
		return nil
	})
	return result, err
}

// anonymousJudge redacts both participants before preparing the scoring prompt.
// The original vote and candidate strings remain in the encrypted round.
type anonymousJudge struct {
	next decision.Judge
	mask pairMask
}

func (j anonymousJudge) Evaluate(ctx context.Context, title string, options []string, notes [2]string) ([][2]float64, error) {
	title = j.mask.text(title)
	if title == "" {
		return nil, decision.ErrEvaluation
	}
	cleaned := make([]string, len(options))
	for i, item := range options {
		cleaned[i] = j.mask.text(item)
		if cleaned[i] == "" {
			return nil, decision.ErrEvaluation
		}
	}
	for i, note := range notes {
		notes[i] = j.mask.text(note)
		if note != "" && notes[i] == "" {
			return nil, decision.ErrEvaluation
		}
	}
	return j.next.Evaluate(ctx, title, cleaned, notes)
}

// ChangeDecision releases the single WAL connection before remote scoring and rechecks the round before committing.
func (d *DB) ChangeDecision(ctx context.Context, uid string, q decision.Request, judge decision.Judge) (store.Pair, store.Row, error) {
	var p store.Pair
	var r decision.Round
	var row store.Row
	if q.Action == "share" {
		return p, nil, store.Conflict
	}
	e := d.tx(ctx, func(t *sql.Tx) error {
		var err error
		p, r, _, err = d.readDecisions(ctx, t, uid, q.Couple, 1)
		if err == nil && judge != nil && q.Action == "submit" {
			mask, e := maskForPair(ctx, t, p.ID)
			if e != nil {
				return e
			}
			judge = anonymousJudge{next: judge, mask: mask}
		}
		return err
	})
	if e != nil {
		return p, nil, e
	}
	text, e := r.Apply(ctx, participant(p, uid), q, id(), d.now().Unix(), judge)
	if e != nil {
		return p, nil, e
	}
	e = d.tx(ctx, func(t *sql.Tx) error {
		pair, old, _, err := d.readDecisions(ctx, t, uid, q.Couple, 1)
		if err != nil {
			return err
		}
		if old.ID != q.ID || old.Version != q.Version || pair.A != p.A || pair.B != p.B {
			return store.Conflict
		}
		if q.Action == "confirm" && r.Done {
			card := store.BotCard{Bot: "xuan", Kind: "decision", Title: r.Title, Selected: r.Options[r.Choice], Pending: judge != nil}
			for i, label := range r.Options {
				if i != r.Choice {
					card.Unselected = append(card.Unselected, label)
				}
			}
			if _, err = d.SendBotCard(ctx, t, uid, p.ID, "decision:"+r.ID, card); err != nil {
				return err
			}
		}
		if text != "" {
			client, err := uuid.NewV7()
			if err != nil {
				return fmt.Errorf("create invitation: %w", err)
			}
			s := scope{t: t, uid: uid, cid: p.ID, write: true, now: d.now().Unix()}
			row, _, err = s.Send(ctx, store.Message{ClientMsgID: client.String(), MsgType: "text", ContentMD: text})
			if err != nil {
				return err
			}
			if q.Action == "create" {
				mid, ok := row["id"].(string)
				if !ok {
					return errors.New("missing decision message")
				}
				r.Invite = mid
			}
		}
		raw, err := json.Marshal(r)
		if err != nil {
			return fmt.Errorf("encode round: %w", err)
		}
		cipher, err := crypto.Seal(d.key, "decision:"+p.ID+":"+r.ID, raw)
		if err != nil {
			return fmt.Errorf("protect round: %w", err)
		}
		if q.Action == "create" {
			if old.ID != "" && !old.Done {
				if err = exec(ctx, t, "DELETE FROM decisions WHERE couple_id=? AND id=?", p.ID, old.ID); err != nil {
					return err
				}
			}
			return exec(ctx, t, "INSERT INTO decisions(id,couple_id,payload) VALUES(?,?,?)", r.ID, p.ID, cipher)
		}
		return change(ctx, t, "UPDATE decisions SET payload=? WHERE id=? AND couple_id=?", cipher, r.ID, p.ID)
	})
	return p, row, e
}
