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

// rule fixes the scope on the server. The scope serializes overlapping requests.
type rule struct {
	key  life.Feature
	name string
	pair bool
}

var rules = []rule{
	{life.Review, "恋爱周报", true},
	{life.Receipt, "智能记账", false},
	{life.Date, "约会规划", true},
	{life.Daily, "每日一问", true},
	{life.Reflect, "答案解读", true},
	{life.Memoir, "恋爱回忆录", true},
	{life.Chat, "聊天助手", false},
	{life.Surprise, "纪念日惊喜", false},
	{life.Wish, "心愿规划", true},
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

// lifeSession is reloaded at both reservation and commit, including the current relationship and paid key.
type lifeSession struct {
	uid, cid, key string
	identity      pairMask
	now           time.Time
	state         life.State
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
	s.identity, err = maskForPair(ctx, t, p.ID)
	if err != nil {
		return s, err
	}
	err = t.QueryRowContext(ctx, `SELECT enabled=1 AND key_hash<>'' AND key_hash=?,
 EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id=?)
 FROM finance_ai_config WHERE id=1`, key, uid).Scan(&s.state.Enabled, &s.state.Testing)
	s.state.AutoChat = true
	return s, err
}

// MemoirEnabled checks the same key and tool switches used for generation.
func (d *DB) MemoirEnabled(ctx context.Context, hash string) (bool, error) {
	var enabled bool
	err := d.db.QueryRowContext(ctx, `SELECT enabled=1 AND key_hash<>'' AND key_hash=? AND EXISTS(
        SELECT 1 FROM life_policy WHERE feature='memoir' AND enabled=1)
        FROM finance_ai_config WHERE id=1`, hash).Scan(&enabled)
	return enabled, err
}

// LifeSettings updates a single rule and returns only aggregate usage, including test calls.
func (d *DB) LifeSettings(ctx context.Context, key string, changePolicy *life.Policy) (life.Settings, error) {
	var result life.Settings
	err := d.tx(ctx, func(t *sql.Tx) error {
		if changePolicy != nil {
			p := changePolicy
			if err := change(ctx, t, "UPDATE life_policy SET enabled=? WHERE feature=?", p.Enabled, p.Feature); err != nil {
				return err
			}
		}
		if err := t.QueryRowContext(ctx, "SELECT enabled=1 AND key_hash<>'' AND key_hash=? FROM finance_ai_config WHERE id=1", key).Scan(&result.Enabled); err != nil {
			return err
		}
		week := analysis.Monday(d.now())
		for _, r := range rules {
			u := life.Usage{FeatureState: life.FeatureState{Feature: r.key, Label: r.name}}
			err := t.QueryRowContext(ctx, `SELECT enabled,count(c.token),coalesce(sum(input_tokens),0),coalesce(sum(output_tokens),0)
    FROM life_policy p LEFT JOIN life_calls c ON c.feature=p.feature AND c.created>=? AND c.status='done'
    WHERE p.feature=? GROUP BY p.feature`, week, r.key).Scan(&u.Enabled, &u.Used, &u.InputTokens, &u.OutputTokens)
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
 (feature=? AND scope=? AND testing=? AND ((status IN ('pending','retrying') AND created>?) OR (status='failed' AND created>?))))`,
		token, r.key, s.scope(r), s.state.Testing, now-taskLease, now-30).Scan(&busy)
	if err != nil {
		return err
	}
	if busy {
		return errLifeBusy
	}
	return exec(ctx, t, "INSERT INTO life_calls(token,feature,scope,testing,created,status) VALUES(?,?,?,?,?,'pending')", token, r.key, s.scope(r), s.state.Testing, now)
}

var (
	errLifeBusy = errors.New("请求已提交或刚刚失败，请稍后刷新")
	errLifeOff  = errors.New("此功能暂未启用，请联系管理员")

	errLifePreview = errors.New("预览已过期，或所选内容、权限已变化，请重新预览")
	errLifeSource  = errors.New("素材不可用或内容过长，请调整选择")
)
