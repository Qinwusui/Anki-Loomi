package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"slices"
	"strings"
	"time"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/aitask"
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/store"
)

// retryGroup joins only the explicitly selected failed side of this request.
// An unrelated report for the same month must never consume the open side.
func (d *DB) retryGroup(ctx context.Context, t *sql.Tx, s reviewSession, key string, r review) (string, error) {
	list, err := d.tasks(ctx, t, s.owner(), key)
	if err != nil {
		return "", err
	}
	if len(list) != 1 || list[0].Month != r.data.Month || len(list[0].Parts) != 2 {
		return "", errChanged
	}
	var result string
	var match bool
	for _, p := range list[0].Parts {
		if p.Status == aitask.Done {
			result = p.ResultID
		}
		if p.Status == aitask.Failed && r.shared == (p.Scope == "shared") && slices.Equal(p.Accounts, r.data.Accounts) {
			match = true
		}
	}
	if !match || result == "" {
		return "", errChanged
	}
	var group string
	err = t.QueryRowContext(ctx, `SELECT r.group_id FROM finance_ai_reports r JOIN finance_ai_groups g ON r.group_id=g.id
 WHERE r.id=? AND g.owner=? AND g.couple=? AND g.testing=? AND g.private=? AND r.shared<>?
 AND NOT EXISTS(SELECT 1 FROM finance_ai_reports other WHERE other.group_id=g.id AND other.shared=?)`,
		result, s.uid, s.cid, s.state.Testing, r.private, r.shared, r.shared).Scan(&group)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errChanged
	}
	return group, err
}

// verifyReview rechecks the current grant, data and signed selection before another call.
func (d *DB) verifyReview(ctx context.Context, s reviewSession, q analysis.Request, i int, retry bool) error {
	return d.tx(ctx, func(t *sql.Tx) error {
		if _, err := d.pendingTask(ctx, t, s.owner(), s.state.RequestID, i); err != nil {
			return err
		}
		if err := d.checkSession(ctx, t, s); err != nil {
			return err
		}
		if i == 0 && !retry {
			return nil
		}
		at, nonce, err := previewTime(q, d.now())
		if err != nil {
			return err
		}
		jobs, err := d.prepareJobs(ctx, t, s, q, at)
		if err != nil {
			return err
		}
		s.state.Preview = previewText(s, jobs)
		signed, err := d.signPreview(s, q, nonce)
		if err != nil {
			return err
		}
		if signed != q.Token {
			return errChanged
		}
		return nil
	})
}

// runReviews never replays a successful scope and does not depend on the phone staying online.
func (d *DB) runReviews(parent context.Context, s reviewSession, q analysis.Request, jobs []reviewJob, model analysis.Generator) (analysis.State, error) {
	work, stop := d.runContext(parent, s.state.RequestID)
	defer stop()
	for i, j := range jobs {
		generate := func() (string, error) {
			call, cancel := context.WithTimeout(work, 25*time.Second)
			defer cancel()
			answer, err := model.Generate(call, j.data, j.prompt)
			if call.Err() != nil {
				return "", call.Err()
			}
			answer = aisafe.Text(answer)
			if err == nil && strings.TrimSpace(answer) == "" {
				return "", aitask.ErrRetry
			}
			return answer, err
		}
		var answer string
		err := d.verifyReview(work, s, q, i, false)
		if err == nil {
			answer, err = generate()
		}
		waiting := false
		if errors.Is(err, aitask.ErrRetry) {
			// Record the failed attempt before sleeping. Cancellation only releases the lease.
			var failures int
			settle, release := context.WithTimeout(context.WithoutCancel(work), 5*time.Second)
			e := d.tx(settle, func(t *sql.Tx) error {
				return t.QueryRowContext(settle, "UPDATE finance_ai_slots SET failures=failures+1, failed_at=? WHERE slot=? AND holder=? RETURNING failures", d.now().Unix(), j.slot, q.Token).Scan(&failures)
			})
			release()
			if e != nil {
				return analysis.State{}, e
			}
			waiting = true
			// A one-hour cooldown cannot fit in the original ten-minute consent.
			if failures < 3 {
				if err = d.waitRetry(work); err == nil {
					if err = d.verifyReview(work, s, q, i, true); err == nil {
						waiting = false
						answer, err = generate()
					}
				}
			}
		}
		if e := d.settleReview(work, s, j, i, q.Token, q.RetryID, answer, err, waiting); e != nil {
			return analysis.State{}, e
		}
	}
	ctx, cancel := context.WithTimeout(context.WithoutCancel(parent), 5*time.Second)
	defer cancel()
	out, err := d.Analysis(ctx, s.uid, s.keyHash, analysis.Request{Action: "status", RequestID: s.state.RequestID}, nil)
	out.RequestID = s.state.RequestID
	for _, x := range out.Tasks {
		for _, p := range x.Parts {
			if p.Status == aitask.Failed {
				out.Message = "部分内容未生成，请稍后查看。"
			}
		}
	}
	return out, err
}

// settleReview commits a report and its recovery reference in one transaction.
func (d *DB) settleReview(parent context.Context, s reviewSession, j reviewJob, i int, token, retryID, answer string, callErr error, waiting bool) error {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(parent), 5*time.Second)
	defer cancel()
	return d.tx(ctx, func(t *sql.Tx) error {
		x, e := d.pendingTask(ctx, t, s.owner(), s.state.RequestID, i)
		if errors.Is(e, context.Canceled) {
			return releaseReview(ctx, t, j.slot, token)
		}
		if e != nil {
			return e
		}
		status := outcome(callErr)
		if err := d.checkSession(ctx, t, s); err != nil {
			status = aitask.Cancelled
		}
		// A deleted report cannot receive an answer. Never resurrect it on completion.
		if j.prompt != "" {
			var present bool
			if err := t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM finance_ai_reports WHERE id=?)", j.report.id).Scan(&present); err != nil {
				return err
			}
			if !present {
				status = aitask.Cancelled
			}
		}
		if status == aitask.Cancelled || waiting {
			if err := releaseReview(ctx, t, j.slot, token); err != nil {
				return err
			}
		} else if err := d.finishReview(ctx, t, s, j, token, answer, status != aitask.Done); err != nil {
			return err
		}
		x.Parts[i].Status = status
		if status == aitask.Done {
			x.Parts[i].ResultID = j.report.id
			// The answer alone goes to chat. Keep the question, ledger rows and account IDs private.
			if !s.state.Testing && !j.report.private {
				title := j.report.data.Month + " · 个人账单分析"
				if j.report.shared {
					title = j.report.data.Month + " · 共同账单分析"
				}
				if j.prompt != "" {
					title = "账单追问"
				}
				if _, err := d.SendBotCard(ctx, t, s.uid, s.cid, "analysis:"+s.state.RequestID+":"+x.Parts[i].Scope, store.BotCard{Bot: "zhang", Kind: "analysis", Title: title, Body: answer}); err != nil {
					return err
				}
			}
			// A recovered manual retry also settles the previous incomplete inbox entry.
			if retryID != "" {
				if err := exec(ctx, t, "UPDATE ai_requests SET acknowledged=1 WHERE id=? AND owner=? AND couple=? AND testing=? AND domain='bill'", retryID, s.uid, s.cid, s.state.Testing); err != nil {
					return err
				}
			}
		}
		return d.saveTask(ctx, t, x)
	})
}

// releaseReview keeps any previously earned cooldown, even when a later call is cancelled.
func releaseReview(ctx context.Context, t *sql.Tx, slot, token string) error {
	return exec(ctx, t, `UPDATE finance_ai_slots SET holder='cooling',until_at=CASE
 WHEN failures=0 THEN 0 WHEN failures>=3 THEN failed_at+3600 ELSE failed_at+30 END
 WHERE slot=? AND holder=?`, slot, token)
}
