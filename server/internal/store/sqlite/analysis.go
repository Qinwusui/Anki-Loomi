package sqlite

import (
	"context"
	"crypto/hmac"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
)

var (
	errChanged   = errors.New("预览已过期或数据已变化，请重新预览")
	errExhausted = errors.New("本周额度已用完，请查看已有报告或更改范围")
	errBusy      = errors.New("正在生成或刚刚失败，请稍后刷新报告")
	errDisabled  = errors.New("请管理员先确认 Gemini 付费项目并启用账单分析")
)

// Analysis implements preview/confirm, history and deletion. No SQL connection spans a model call.
func (d *DB) Analysis(ctx context.Context, uid, keyHash string, q analysis.Request, model analysis.Generator) (analysis.State, error) {
	var s reviewSession
	var jobs []reviewJob
	now := d.now()
	err := d.tx(ctx, func(t *sql.Tx) error {
		var e error
		s, e = openReviews(ctx, t, uid, keyHash, now)
		if e != nil {
			return e
		}
		switch q.Action {
		case "delete", "delete_question":
			if e = d.deleteReview(ctx, t, s, q); e != nil {
				return e
			}
		case "", "preview", "confirm":
		default:
			return store.Bad
		}
		if e = d.overview(ctx, t, &s); e != nil {
			return e
		}
		if q.Action != "preview" && q.Action != "confirm" {
			return nil
		}
		if !s.state.Enabled || model == nil {
			return errDisabled
		}
		at, nonce, e := previewTime(q, now)
		if e != nil {
			return e
		}
		jobs, e = d.prepareJobs(ctx, t, s, q, at)
		if e != nil {
			return e
		}
		s.state.Preview = previewText(s, jobs)
		token, e := d.signPreview(s, q, nonce)
		if e != nil {
			return e
		}
		if q.Action == "preview" {
			s.state.Token = token
			return nil
		}
		if !hmac.Equal([]byte(q.Token), []byte(token)) {
			return errChanged
		}
		return reserveReviews(ctx, t, s, jobs, q.Token, now.Unix())
	})
	if err != nil {
		s.state.Preview = ""
		switch {
		case errors.Is(err, insights.ErrNoData):
			s.state.Message = "所选个人或共同范围没有可分析的收支，请调整范围"
		case errors.Is(err, insights.ErrTooManyDetails):
			s.state.Message = "明细超过 200 笔，请改用汇总或减少账户"
		case errors.Is(err, insights.ErrInvalidData):
			s.state.Message = "请检查所选月份、币种和金额"
		case errors.Is(err, errChanged):
			s.state.Message = errChanged.Error()
		case errors.Is(err, errExhausted):
			s.state.Message = errExhausted.Error()
		case errors.Is(err, errBusy):
			s.state.Message = errBusy.Error()
		case errors.Is(err, errDisabled):
			s.state.Message = errDisabled.Error()
		default:
			return analysis.State{}, err
		}
		return s.state, nil
	}
	if q.Action != "confirm" {
		return s.state, nil
	}

	var failures []string
	for i, job := range jobs {
		if ctx.Err() != nil {
			return analysis.State{}, ctx.Err()
		}
		if i > 0 {
			// A second scope never starts after revocation or a test-mode switch.
			if err = d.tx(ctx, func(t *sql.Tx) error { return d.checkSession(ctx, t, s) }); err != nil {
				return analysis.State{}, err
			}
		}
		call, cancel := context.WithTimeout(ctx, 25*time.Second)
		answer, providerErr := model.Generate(call, job.data, job.prompt)
		cancel()
		if ctx.Err() != nil {
			return analysis.State{}, ctx.Err()
		}
		failed := providerErr != nil || strings.TrimSpace(answer) == ""
		if failed {
			name := "个人分析"
			if job.report.shared {
				name = "共同分析"
			}
			if job.prompt != "" {
				name = "追问"
			}
			failures = append(failures, name)
		}
		retry := ""
		if len(jobs) == 2 {
			retry = jobs[1-i].signature
		}
		err = d.tx(ctx, func(t *sql.Tx) error {
			if e := d.checkSession(ctx, t, s); e != nil {
				return e
			}
			return d.finishReview(ctx, t, s, job, q.Token, answer, retry, failed)
		})
		if err != nil {
			return analysis.State{}, err
		}
	}
	out, err := d.Analysis(ctx, uid, keyHash, analysis.Request{}, nil)
	if len(failures) > 0 {
		out.Message = strings.Join(failures, "、") + "未生成，未扣对应额度。请稍后仅重试失败部分"
	}
	return out, err
}

// checkSession prevents an in-flight write into a new pair or a different test mode.
func (d *DB) checkSession(ctx context.Context, t *sql.Tx, s reviewSession) error {
	current, err := openReviews(ctx, t, s.uid, s.keyHash, d.now())
	if err != nil {
		return err
	}
	if current.cid != s.cid || current.state.Testing != s.state.Testing || !current.state.Enabled {
		return store.Forbidden
	}
	return nil
}

// reserveReviews atomically claims every selected scope. A crash leaves only a bounded lease.
func reserveReviews(ctx context.Context, t *sql.Tx, s reviewSession, jobs []reviewJob, token string, now int64) error {
	if err := exec(ctx, t, "DELETE FROM finance_ai_tokens WHERE expires<?", now); err != nil {
		return err
	}
	if err := exec(ctx, t, "DELETE FROM finance_ai_slots WHERE until_at<?", now-86400); err != nil {
		return err
	}
	res, err := t.ExecContext(ctx, "INSERT OR IGNORE INTO finance_ai_tokens VALUES(?,?)", token, now+consentTTL)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return errChanged
	}
	group := id()
	if len(jobs) == 1 && jobs[0].prompt == "" {
		// A retry for the exact failed account selection inherits the original two-question budget.
		err = t.QueryRowContext(ctx, `SELECT id FROM finance_ai_groups WHERE couple=? AND owner=? AND week=?
     AND testing=? AND retry=? ORDER BY rowid DESC LIMIT 1`, s.cid, s.uid, s.week, s.state.Testing, jobs[0].signature).Scan(&group)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
	}
	for i, j := range jobs {
		if j.prompt == "" {
			jobs[i].report.group = group
			jobs[i].report.id = id()
		}
		res, err = t.ExecContext(ctx, `INSERT INTO finance_ai_slots(slot,until_at,holder) VALUES(?,?,?)
    ON CONFLICT(slot) DO UPDATE SET until_at=excluded.until_at,holder=excluded.holder
    WHERE finance_ai_slots.until_at<=?`, j.slot, now+75, token, now)
		if err != nil {
			return err
		}
		n, err = res.RowsAffected()
		if err != nil {
			return err
		}
		if n != 1 {
			return errBusy
		}
	}
	return nil
}

// finishReview charges only a valid result. Repeated failures back off for up to one hour.
func (d *DB) finishReview(ctx context.Context, t *sql.Tx, s reviewSession, j reviewJob, token, answer, retry string, failed bool) error {
	if failed {
		return change(ctx, t, `UPDATE finance_ai_slots SET failures=failures+1,until_at=?+
    CASE WHEN failures>=2 THEN 3600 ELSE 30 END,holder='cooling' WHERE slot=? AND holder=?`, d.now().Unix(), j.slot, token)
	}
	if s.state.Testing || j.prompt != "" {
		if err := change(ctx, t, "DELETE FROM finance_ai_slots WHERE slot=? AND holder=?", j.slot, token); err != nil {
			return err
		}
	} else if err := change(ctx, t, "UPDATE finance_ai_slots SET until_at=?,holder='used' WHERE slot=? AND holder=?", s.state.ResetAt, j.slot, token); err != nil {
		return err
	}
	r := j.report
	if j.prompt != "" {
		// Re-read so a concurrent question deletion cannot be undone by an in-flight answer.
		rows, err := d.reviews(ctx, t, s, r.id)
		if err != nil {
			return err
		}
		if len(rows) != 1 {
			return store.Conflict
		}
		r = rows[0]
		if err = change(ctx, t, "UPDATE finance_ai_groups SET asked=asked+1 WHERE id=? AND (testing OR asked<2)", r.group); err != nil {
			return err
		}
		r.data.Questions = append(r.data.Questions, storedQuestion{ID: id(), Author: s.uid, Question: j.question, Answer: answer})
		return d.saveReview(ctx, t, s, r, false)
	}
	err := exec(ctx, t, `INSERT INTO finance_ai_groups(id,couple,owner,testing,week,retry) VALUES(?,?,?,?,?,?)
  ON CONFLICT(id) DO UPDATE SET retry=''`, r.group, s.cid, s.uid, s.state.Testing, s.week, retry)
	if err != nil {
		return fmt.Errorf("record review group: %w", err)
	}
	r.data.Answer = answer
	return d.saveReview(ctx, t, s, r, true)
}
