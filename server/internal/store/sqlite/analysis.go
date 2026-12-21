package sqlite

import (
	"context"
	"crypto/hmac"
	"database/sql"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/aitask"
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
)

var (
	errChanged  = errors.New("预览已过期或数据已变化，请重新预览")
	errBusy     = errors.New("正在生成或刚刚失败，请稍后刷新报告")
	errDisabled = errors.New("账单分析暂未启用")
)

// Analysis implements preview/confirm, history and deletion. No SQL connection spans a model call.
func (d *DB) Analysis(ctx context.Context, uid, keyHash string, q analysis.Request, model analysis.Generator) (analysis.State, error) {
	var s reviewSession
	var jobs []reviewJob
	now := d.now()
	err := d.tx(ctx, func(t *sql.Tx) error {
		var e error
		s, e = openReviews(ctx, t, uid, keyHash, now)
		s.state.AutoChat = true
		s.state.PrivatePreview = true
		// Separate wire actions fail closed against servers which only know preview/confirm.
		switch q.Action {
		case "private_preview":
			s.private, q.Action = true, "preview"
		case "private_confirm":
			s.private, q.Action = true, "confirm"
		}
		if e != nil {
			return e
		}
		switch q.Action {
		case "share":
			if e = d.shareReview(ctx, t, s, q.ReportID); e != nil {
				return e
			}
			s.state.Message = "已分享这份解读到两人聊天"
		case "delete", "delete_question":
			if e = d.deleteReview(ctx, t, s, q); e != nil {
				return e
			}
		case "", "preview", "confirm", "status", "ack", "cancel":
		default:
			return store.Bad
		}
		if e = d.overview(ctx, t, &s); e != nil {
			return e
		}
		if q.Action != "preview" && q.Action != "confirm" {
			s.state.Tasks, e = d.taskAction(ctx, t, s.owner(), q.Action, q.RequestID)
			if q.Action == "cancel" && len(s.state.Tasks) == 0 {
				s.state.Message = "已记录取消请求"
			}
			return e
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
			s.state.RequestID = requestID(token)
			return nil
		}
		if !hmac.Equal([]byte(q.Token), []byte(token)) {
			return errChanged
		}
		s.state.RequestID = requestID(token)
		if e = reserveReviews(ctx, t, s, jobs, q.Token, now.Unix()); e != nil {
			return e
		}
		x := aitask.Task{ID: s.state.RequestID, Feature: "bill", Month: q.Month}
		for _, j := range jobs {
			p := aitask.Part{Scope: "mine", Accounts: j.report.data.Accounts, Status: aitask.Pending}
			if j.report.shared {
				p.Scope = "shared"
			}
			if j.prompt != "" {
				x.Feature = "ask"
				p.Scope = "ask"
				p.Accounts = nil
				x.Month = j.report.data.Month
			}
			x.Parts = append(x.Parts, p)
		}
		return d.createTask(ctx, t, s.owner(), x)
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
		case errors.Is(err, errTaskCancelled):
			s.state.Message = errTaskCancelled.Error()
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

	return d.runReviews(ctx, s, q, jobs, model)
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
	if jobs[0].report.group != "" {
		group = jobs[0].report.group
	}
	for i, j := range jobs {
		if j.prompt == "" {
			jobs[i].report.group = group
			jobs[i].report.id = id()
		}
		res, err = t.ExecContext(ctx, `INSERT INTO finance_ai_slots(slot,until_at,holder) VALUES(?,?,?)
    ON CONFLICT(slot) DO UPDATE SET until_at=excluded.until_at,holder=excluded.holder
    WHERE finance_ai_slots.until_at<=?`, j.slot, now+taskLease, token, now)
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

// finishReview releases the lock after success. Repeated failures back off for up to one hour.
func (d *DB) finishReview(ctx context.Context, t *sql.Tx, s reviewSession, j reviewJob, token, answer string, failed bool) error {
	if failed {
		return change(ctx, t, `UPDATE finance_ai_slots SET failures=failures+1,failed_at=?1,until_at=?1+
    CASE WHEN failures>=2 THEN 3600 ELSE 30 END,holder='cooling' WHERE slot=? AND holder=?`, d.now().Unix(), j.slot, token)
	}
	if err := change(ctx, t, "DELETE FROM finance_ai_slots WHERE slot=? AND holder=?", j.slot, token); err != nil {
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
		r.data.Questions = append(r.data.Questions, storedQuestion{ID: id(), Author: s.uid, Question: j.question, Answer: answer})
		return d.saveReview(ctx, t, s, r, false)
	}
	err := exec(ctx, t, `INSERT INTO finance_ai_groups(id,couple,owner,testing,week,private) VALUES(?,?,?,?,?,?)
  ON CONFLICT(id) DO NOTHING`, r.group, s.cid, s.uid, s.state.Testing, s.week, r.private)
	if err != nil {
		return fmt.Errorf("record review group: %w", err)
	}
	r.data.Answer = answer
	return d.saveReview(ctx, t, s, r, true)
}
