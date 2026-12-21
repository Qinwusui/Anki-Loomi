package sqlite

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/insights"
	"com.anki.loomi/server/internal/store"
)

// A work item sends exactly one independent model request. The question remains in its original scope, with chat delivery restricted to legacy jobs.
type reviewJob struct {
	question     string
	report       review
	data         []insights.Summary
	prompt, slot string
}

// accountSets checks every ID, including accounts without any transactions.
func accountSets(ctx context.Context, t *sql.Tx, s reviewSession, ids []string) ([2][]string, error) {
	var sets [2][]string
	if len(ids) < 1 || len(ids) > 200 {
		return sets, store.Bad
	}
	ids = slices.Clone(ids)
	slices.Sort(ids)
	for i, key := range ids {
		if key == "" || i > 0 && ids[i-1] == key {
			return sets, store.Bad
		}
		var shared bool
		err := t.QueryRowContext(ctx, `SELECT pool_type='shared' FROM finance_accounts
  WHERE couple_id=? AND id=? AND (owner_user_id=? OR pool_type='shared')`, s.cid, key, s.uid).Scan(&shared)
		if errors.Is(err, sql.ErrNoRows) {
			return sets, store.Forbidden
		}
		if err != nil {
			return sets, err
		}
		j := 0
		if shared {
			j = 1
		}
		sets[j] = append(sets[j], key)
	}
	return sets, nil
}

// summary projects only approved fields for the requested two-month window.
func summary(ctx context.Context, t *sql.Tx, s reviewSession, r review, at time.Time, details bool) (out insights.Summary, err error) {
	start, err := time.ParseInLocation("2006-01", r.data.Month, analysis.Beijing)
	if err != nil {
		return out, store.Bad
	}
	accounts, err := json.Marshal(r.data.Accounts)
	if err != nil {
		return out, err
	}
	rows, err := t.QueryContext(ctx, `SELECT x.occurred_at,a.currency,x.tx_type,coalesce(x.category,''),x.amount_cents,x.operator_id=?
 FROM finance_transactions x JOIN finance_accounts a ON a.id=x.account_id AND a.couple_id=x.couple_id
 WHERE x.couple_id=? AND a.id IN (SELECT value FROM json_each(?))
 AND ((a.pool_type='shared' AND ?) OR a.owner_user_id=?)
 AND x.occurred_at>=? AND x.occurred_at<? AND x.created_at<=?
 ORDER BY x.occurred_at,x.id`, r.owner, s.cid, string(accounts), r.shared, s.uid, start.AddDate(0, -1, 0).Unix(), start.AddDate(0, 1, 0).Unix(), at.Unix())
	if err != nil {
		return out, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	var entries []insights.Entry
	for rows.Next() {
		var entry insights.Entry
		var when int64
		if err = rows.Scan(&when, &entry.Currency, &entry.Kind, &entry.Category, &entry.Cents, &entry.Mine); err != nil {
			return out, err
		}
		// The private cloud report uses booked cash flows, never device-only adjustments.
		if r.private {
			switch strings.TrimSpace(entry.Category) {
			case "期初", "还款本金", "还款", "信用卡还款", "转账", "转入", "转出", "对账补差":
				continue
			}
		}
		entry.Date = time.Unix(when, 0)
		entries = append(entries, entry)
	}
	if err = rows.Err(); err != nil {
		return out, err
	}
	return insights.Analyze(entries, r.data.Month, at, r.shared, details)
}

// prepareJobs separates personal and shared data before computing any model input.
func (d *DB) prepareJobs(ctx context.Context, t *sql.Tx, s reviewSession, q analysis.Request, at time.Time) ([]reviewJob, error) {
	if q.ReportID != "" {
		if s.private || q.RetryID != "" {
			return nil, errChanged
		}
		return d.followup(ctx, t, s, q)
	}
	if q.Question != "" || q.Combined {
		return nil, store.Bad
	}
	sets, err := accountSets(ctx, t, s, q.Accounts)
	if err != nil {
		return nil, err
	}
	var jobs []reviewJob
	for i, accounts := range sets {
		if len(accounts) == 0 {
			continue
		}
		r := review{private: s.private, owner: s.uid, created: at.Unix(), shared: i == 1, data: storedReview{Month: q.Month, Accounts: accounts}}
		data, e := summary(ctx, t, s, r, at, q.Details)
		if e != nil {
			return nil, e
		}
		r.data.Summary = data
		r.data.Summary.Details = nil
		r.data.FromDetails = q.Details
		jobs = append(jobs, reviewJob{report: r, slot: s.scopeKey(r.shared), data: []insights.Summary{data}})
	}
	if q.RetryID != "" {
		if len(jobs) != 1 {
			return nil, errChanged
		}
		group, e := d.retryGroup(ctx, t, s, q.RetryID, jobs[0].report)
		if e != nil {
			return nil, e
		}
		jobs[0].report.group = group
	}
	return jobs, nil
}

// followup uses the original snapshot. Opting into details never adds later transactions.
func (d *DB) followup(ctx context.Context, t *sql.Tx, s reviewSession, q analysis.Request) ([]reviewJob, error) {
	if strings.TrimSpace(q.Question) == "" || utf8.RuneCountInString(q.Question) > 300 {
		return nil, store.Bad
	}
	rows, err := d.reviews(ctx, t, s, "")
	if err != nil {
		return nil, err
	}
	index := slices.IndexFunc(rows, func(r review) bool { return r.id == q.ReportID })
	if index < 0 {
		return nil, store.Forbidden
	}
	r := rows[index]
	// Even the owner cannot feed a private report into the auto-publishing Q&A flow.
	if r.private {
		return nil, store.Forbidden
	}
	scopes := []review{r}
	if q.Combined {
		if r.shared {
			return nil, store.Forbidden
		}
		i := slices.IndexFunc(rows, func(other review) bool { return other.group == r.group && other.shared })
		if i < 0 {
			return nil, store.Forbidden
		}
		scopes = append(scopes, rows[i])
	}
	job := reviewJob{report: r, slot: "ask:" + r.group}
	for _, part := range scopes {
		data := part.data.Summary
		if q.Details {
			fresh, e := summary(ctx, t, s, part, time.Unix(part.created, 0), true)
			if e != nil {
				return nil, e
			}
			check := fresh
			check.Details = nil
			if check.Preview() != data.Preview() {
				return nil, errChanged
			}
			data = fresh
		}
		job.data = append(job.data, data)
	}
	// A reference such as “this suggestion” needs its original interpretation.
	// Do not resend earlier questions, or answers derived from a one-time detail grant.
	var contextText strings.Builder
	for _, part := range scopes {
		if part.data.FromDetails {
			continue
		}
		label := "个人"
		if part.shared {
			label = "共同"
		}
		fmt.Fprintf(&contextText, "%s报告节选：%.1800s\n", label, part.data.Answer)
	}
	job.question = q.Question
	if aisafe.Text(q.Question) == "" {
		return nil, store.Bad
	}
	job.prompt = s.identity.text(contextText.String() + "本次提问：" + q.Question)
	return []reviewJob{job}, nil
}

// previewText is also covered by the single-use consent signature.
func previewText(s reviewSession, jobs []reviewJob) string {
	var text strings.Builder
	if s.state.Testing {
		text.WriteString("测试模式 · 仅自己可见\n")
	}
	for _, job := range jobs {
		scope := "我的账户"
		if job.report.shared {
			scope = "共同账户"
			if !job.report.private && !s.state.Testing {
				scope += " · 双方可见"
			}
		}
		if len(job.data) == 2 {
			scope = "合并追问"
		}
		if job.report.private {
			scope += " · 仅本人预览，不自动分享"
		} else if !s.state.Testing {
			scope += " · 生成结果自动发送至两人聊天"
		}
		text.WriteString(scope + "\n")
		for _, item := range job.data {
			text.WriteString(aisafe.Text(item.Preview()) + "\n")
		}
		if job.prompt != "" {
			text.WriteString(aisafe.Text(job.prompt) + "\n")
		}
	}
	return text.String()
}

// signPreview binds the one-time nonce to the precise selection, data, visibility and billing key.
func (d *DB) signPreview(s reviewSession, q analysis.Request, nonce string) (string, error) {
	q.Token = ""
	q.Action = "preview"
	mac := hmac.New(sha256.New, d.key)
	err := json.NewEncoder(mac).Encode([]any{"finance-v1", nonce, s.uid, s.cid, s.keyHash, s.week, s.state.Testing, q, s.state.Preview})
	if err != nil {
		return "", err
	}
	return nonce + "." + hex.EncodeToString(mac.Sum(nil)), nil
}

const consentTTL = 600

// previewTime reconstructs the same snapshot and rejects expired or cross-week confirmations.
func previewTime(q analysis.Request, now time.Time) (time.Time, string, error) {
	if q.Action == "preview" {
		return time.Unix(now.Unix(), 0), fmt.Sprintf("%d.%s", now.Unix(), id()), nil
	}
	parts := strings.Split(q.Token, ".")
	if len(parts) != 3 {
		return now, "", errChanged
	}
	stamp, err := strconv.ParseInt(parts[0], 10, 64)
	at := time.Unix(stamp, 0)
	if err != nil || stamp > now.Unix() || stamp < now.Unix()-consentTTL || analysis.Monday(at) != analysis.Monday(now) {
		return now, "", errChanged
	}
	return at, parts[0] + "." + parts[1], nil
}
