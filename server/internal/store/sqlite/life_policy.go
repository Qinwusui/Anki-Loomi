package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// rule fixes the scope on the server. User-provided text never partitions an allowance.
type rule struct {
	key          life.Feature
	name, window string
	pair         bool
}

var rules = []rule{
	{life.Review, "恋爱周报", "每对每周", true},
	{life.Receipt, "智能记账", "每人每天", false},
	{life.Date, "约会规划", "每对每周", true},
	{life.Daily, "每日一问", "每对每月", true},
	{life.Reflect, "答案解读", "每对每天", true},
	{life.Memoir, "恋爱回忆录", "每对每月", true},
	{life.Chat, "聊天助手", "每人每天", false},
	{life.Surprise, "纪念日惊喜", "每人每周", false},
	{life.Wish, "心愿规划", "每对每周", true},
}

// midnight is the Beijing-day boundary for the local question calendar.
func midnight(now time.Time) int64 {
	local := now.In(analysis.Beijing)
	return time.Date(local.Year(), local.Month(), local.Day(), 0, 0, 0, 0, analysis.Beijing).Unix()
}

func (r rule) start(now time.Time) int64 {
	switch r.key {
	case life.Receipt, life.Chat, life.Reflect:
		return midnight(now)
	case life.Daily, life.Memoir:
		return midnight(now) - int64(now.In(analysis.Beijing).Day()-1)*86400
	case life.Review, life.Date, life.Wish, life.Surprise:
		return analysis.Monday(now)
	}
	return 0
}

// lifeSession is reloaded at both reservation and commit, including consent revisions.
type lifeSession struct {
	uid, cid, key, mine, partner string
	now                          time.Time
	state                        life.State
}

func (s lifeSession) scope(r rule) string {
	if r.pair && !s.state.Testing {
		return "pair:" + s.cid
	}
	return "user:" + s.uid
}

// openLife uses the same key confirmation and test isolation as bill analysis.
func (d *DB) openLife(ctx context.Context, t *sql.Tx, uid, key string) (lifeSession, error) {
	s := lifeSession{uid: uid, key: key, now: d.now()}
	p, err := lookup(ctx, t, uid, s.now.Unix())
	if err != nil {
		return s, err
	}
	if p.Status != "active" {
		return s, store.Forbidden
	}
	s.cid = p.ID
	err = t.QueryRowContext(ctx, `SELECT enabled=1 AND key_hash<>'' AND key_hash=?,
 EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id=?),
 coalesce((SELECT revision FROM life_consent WHERE couple=? AND member=?),''),
 coalesce((SELECT revision FROM life_consent WHERE couple=? AND member<>?),'')
 FROM finance_ai_config WHERE id=1`, key, uid, p.ID, uid, p.ID, uid).Scan(&s.state.Enabled, &s.state.Testing, &s.mine, &s.partner)
	s.state.Consent = s.mine != ""
	s.state.PartnerConsent = s.partner != ""
	return s, err
}

// quota exposes successful usage only. In-flight calls are checked in the write transaction.
func (s lifeSession) quota(ctx context.Context, t *sql.Tx, r rule) (life.Quota, error) {
	q := life.Quota{Feature: r.key, Label: r.name, Window: r.window}
	var used int
	err := t.QueryRowContext(ctx, `SELECT enabled,maximum,(SELECT count(*) FROM life_calls
 WHERE feature=? AND scope=? AND created>=? AND testing=? AND status='done')
 FROM life_policy WHERE feature=?`, r.key, s.scope(r), r.start(s.now), s.state.Testing, r.key).Scan(&q.Enabled, &q.Limit, &used)
	q.Remaining = max(0, q.Limit-used)
	if s.state.Testing {
		q.Remaining = -1
	}
	return q, err
}

// LifeSettings updates a single rule and returns only aggregate usage, including test calls.
func (d *DB) LifeSettings(ctx context.Context, key string, changePolicy *life.Policy) (life.Settings, error) {
	var result life.Settings
	err := d.tx(ctx, func(t *sql.Tx) error {
		if changePolicy != nil {
			p := changePolicy
			if p.Limit < 1 || p.Limit > 100 {
				return store.Bad
			}
			if err := change(ctx, t, "UPDATE life_policy SET enabled=?,maximum=? WHERE feature=?", p.Enabled, p.Limit, p.Feature); err != nil {
				return err
			}
		}
		if err := t.QueryRowContext(ctx, "SELECT enabled=1 AND key_hash<>'' AND key_hash=? FROM finance_ai_config WHERE id=1", key).Scan(&result.Enabled); err != nil {
			return err
		}
		week := analysis.Monday(d.now())
		for _, r := range rules {
			u := life.Usage{Quota: life.Quota{Feature: r.key, Label: r.name, Window: r.window}}
			err := t.QueryRowContext(ctx, `SELECT enabled,maximum,count(c.token),coalesce(sum(input_tokens),0),coalesce(sum(output_tokens),0)
    FROM life_policy p LEFT JOIN life_calls c ON c.feature=p.feature AND c.created>=? AND c.status='done'
    WHERE p.feature=? GROUP BY p.feature`, week, r.key).Scan(&u.Enabled, &u.Limit, &u.Used, &u.InputTokens, &u.OutputTokens)
			if err != nil {
				return err
			}
			result.Features = append(result.Features, u)
		}
		return nil
	})
	return result, err
}

// reserve serializes confirmations across both phones without holding SQL open during inference.
func (s lifeSession) reserve(ctx context.Context, t *sql.Tx, r rule, token string) error {
	now := s.now.Unix()
	if err := exec(ctx, t, "DELETE FROM life_calls WHERE created<?", now-35*86400); err != nil {
		return err
	}
	var busy bool
	err := t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM life_calls WHERE token=? OR
 (feature=? AND scope=? AND testing=? AND ((status='pending' AND created>?) OR (status='failed' AND created>?))))`,
		token, r.key, s.scope(r), s.state.Testing, now-75, now-30).Scan(&busy)
	if err != nil {
		return err
	}
	if busy {
		return errLifeBusy
	}
	return exec(ctx, t, "INSERT INTO life_calls(token,feature,scope,testing,created,status) VALUES(?,?,?,?,?,'pending')", token, r.key, s.scope(r), s.state.Testing, now)
}

var (
	errLifeBusy    = errors.New("请求已提交或刚刚失败，请稍后刷新")
	errLifeQuota   = errors.New("本期额度已用完，请查看历史草稿")
	errLifeOff     = errors.New("此功能暂未启用，请联系管理员")
	errLifeConsent = errors.New("请双方在生活助手开启聊天授权，再选择消息")
	errLifePreview = errors.New("预览已过期，或所选内容、权限已变化，请重新预览")
	errLifeSource  = errors.New("素材不可用或内容过长，请调整选择")
)
