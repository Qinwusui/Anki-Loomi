package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
)

// reviewSession binds all access decisions to the current authenticated membership.
type reviewSession struct {
	uid, cid, keyHash string
	week              int64
	state             analysis.State
}

// openReviews checks paid-key approval and admin overrides in the same snapshot as membership.
func openReviews(ctx context.Context, t *sql.Tx, uid, keyHash string, now time.Time) (reviewSession, error) {
	s := reviewSession{uid: uid, keyHash: keyHash, week: analysis.Monday(now)}
	pair, err := lookup(ctx, t, uid, now.Unix())
	if err != nil {
		return s, err
	}
	if pair.Status != "active" {
		return s, store.Forbidden
	}
	s.cid = pair.ID
	s.state.ResetAt = s.week + 7*86400
	err = t.QueryRowContext(ctx, `SELECT enabled AND key_hash<>'' AND key_hash=?,
 EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id=?)
 FROM finance_ai_config WHERE id=1`, keyHash, uid).Scan(&s.state.Enabled, &s.state.Testing)
	return s, err
}

// scopeKey does not depend on selected accounts or month. Personal use follows the user across pairs.
func (s reviewSession) scopeKey(shared bool) string {
	key := "mine:" + s.uid
	if shared {
		key = "shared:" + s.cid
	}
	if s.state.Testing {
		key = "test:" + s.uid + ":" + key
	}
	return fmt.Sprintf("%d:%s", s.week, key)
}

// storedReview stays encrypted; details are only materialized for a single provider request.
type storedReview struct {
	FromDetails bool // Do not reuse an interpretation based on a one-time detail grant.
	Month       string
	Accounts    []string
	Summary     insights.Summary
	Answer      string
	Questions   []storedQuestion
}
type storedQuestion struct{ ID, Author, Question, Answer string }

// review joins clear access metadata to one authorized, decrypted scope.
type review struct {
	id, group, owner, pending string
	week, created             int64
	asked                     int
	shared                    bool
	data                      storedReview
}

// reviews applies visibility filters in SQL before decrypting any payload.
func (d *DB) reviews(ctx context.Context, t *sql.Tx, s reviewSession, only string) (out []review, err error) {
	rows, err := t.QueryContext(ctx, `SELECT r.id,g.id,g.owner,r.pending,g.week,r.created,g.asked,r.shared,r.payload
 FROM finance_ai_groups g JOIN finance_ai_reports r ON g.id=r.group_id
 WHERE g.couple=? AND g.testing=? AND (g.owner=? OR (g.testing=0 AND r.shared=1)) AND (?='' OR r.id=?)
 ORDER BY r.created DESC,r.rowid DESC`, s.cid, s.state.Testing, s.uid, only, only)
	if err != nil {
		return nil, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var r review
		var cipher []byte
		if err = rows.Scan(&r.id, &r.group, &r.owner, &r.pending, &r.week, &r.created, &r.asked, &r.shared, &cipher); err != nil {
			return nil, err
		}
		data, e := crypto.Open(d.key, "finance:"+s.cid+":"+r.id, cipher)
		if e != nil {
			return nil, fmt.Errorf("decrypt review: %w", e)
		}
		if e = json.Unmarshal(data, &r.data); e != nil {
			return nil, fmt.Errorf("read review: %w", e)
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// saveReview commits the sanitized snapshot or adds/removes a question in that scope.
func (d *DB) saveReview(ctx context.Context, t *sql.Tx, s reviewSession, r review, create bool) error {
	if len(r.data.Summary.Details) > 0 {
		return store.Bad
	}
	data, err := json.Marshal(r.data)
	if err != nil {
		return fmt.Errorf("encode review: %w", err)
	}
	cipher, err := crypto.Seal(d.key, "finance:"+s.cid+":"+r.id, data)
	if err != nil {
		return fmt.Errorf("encrypt review: %w", err)
	}
	if create {
		return exec(ctx, t, "INSERT INTO finance_ai_reports(id,group_id,shared,created,payload) VALUES(?,?,?,?,?)", r.id, r.group, r.shared, r.created, cipher)
	}
	return change(ctx, t, "UPDATE finance_ai_reports SET payload=? WHERE id=?", cipher, r.id)
}

// view projects deletion rights and remaining questions without disclosing private text.
func (r review) view(s reviewSession) analysis.Report {
	n := 2 - r.asked
	if s.state.Testing {
		n = -1
	}
	if s.week != r.week {
		n = 0
	}
	result := analysis.Report{ID: r.id, GroupID: r.group, Shared: r.shared, Owner: r.owner == s.uid,
		Month: r.data.Month, CreatedAt: r.created, Accounts: r.data.Accounts, Answer: r.data.Answer, Totals: r.data.Summary.Totals,
		Remaining: n, PendingDelete: r.pending != "", RequestedByMe: r.pending == s.uid, Questions: []analysis.Question{}}
	for _, q := range r.data.Questions {
		result.Questions = append(result.Questions, analysis.Question{ID: q.ID, Mine: q.Author == s.uid, Question: q.Question, Answer: q.Answer})
	}
	return result
}

// deleteReview requires a second distinct member to remove a shared production report.
func (d *DB) deleteReview(ctx context.Context, t *sql.Tx, s reviewSession, q analysis.Request) error {
	rows, err := d.reviews(ctx, t, s, q.ReportID)
	if err != nil {
		return err
	}
	for _, r := range rows {
		if q.Action == "delete_question" {
			for i, question := range r.data.Questions {
				if question.ID == q.QuestionID && question.Author == s.uid {
					r.data.Questions = slices.Delete(r.data.Questions, i, i+1)
					return d.saveReview(ctx, t, s, r, false)
				}
			}
		} else if r.id == q.ReportID {
			if r.shared && !s.state.Testing && (r.pending == "" || r.pending == s.uid) {
				return change(ctx, t, "UPDATE finance_ai_reports SET pending=? WHERE id=?", s.uid, r.id)
			}
			if err = change(ctx, t, "DELETE FROM finance_ai_reports WHERE id=?", r.id); err != nil {
				return err
			}
			return exec(ctx, t, "DELETE FROM finance_ai_groups WHERE id=? AND NOT EXISTS(SELECT 1 FROM finance_ai_reports WHERE group_id=?)", r.group, r.group)
		}
	}
	return store.Forbidden
}

// overview reads completed allowances separately from ephemeral generation locks.
func (d *DB) overview(ctx context.Context, t *sql.Tx, s *reviewSession) error {
	state := &s.state
	state.Reports = []analysis.Report{}
	err := t.QueryRowContext(ctx, `SELECT NOT EXISTS(SELECT 1 FROM finance_ai_slots WHERE slot=? AND holder='used'),
 NOT EXISTS(SELECT 1 FROM finance_ai_slots WHERE slot=? AND holder='used')`, s.scopeKey(false), s.scopeKey(true)).Scan(&state.MineAvailable, &state.SharedAvailable)
	if err != nil {
		return err
	}
	rows, err := d.reviews(ctx, t, *s, "")
	if err != nil {
		return err
	}
	for _, row := range rows {
		state.Reports = append(state.Reports, row.view(*s))
	}
	return nil
}
