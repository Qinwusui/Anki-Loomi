package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/store"
)

// One active test pair and a controlled wall clock, independent of the host date.
func jobFixture(t *testing.T, hour int) (*DB, string) {
	t.Helper()
	d := fixture(t)
	d.now = func() time.Time { return time.Date(2026, 12, 20, hour, 0, 0, 0, analysis.Beijing) }
	p, err := d.Pair(t.Context(), "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(t.Context(), `UPDATE couples SET created_at=0,status=CASE WHEN id=? THEN 'active' ELSE 'archived' END`, p.ID)
	must(t, err)
	return d, p.ID
}

func jobMessage(t *testing.T, d *DB, cid, owner, content string, when int64) string {
	t.Helper()
	mid := id()
	_, err := d.db.ExecContext(t.Context(), `INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at)
 SELECT ?,?,?,?,coalesce(max(seq),0)+1,'text',?,? FROM messages WHERE couple_id=?`, mid, cid, owner, id(), content, when, cid)
	must(t, err)
	return mid
}

func jobCount(t *testing.T, d *DB, cid, kind string) int {
	t.Helper()
	var n int
	must(t, d.db.QueryRowContext(t.Context(), `SELECT count(*) FROM messages WHERE couple_id=? AND json_extract(bot_card,'$.kind')=?`, cid, kind).Scan(&n))
	return n
}

func TestBotWeeklyWindowAndRetry(t *testing.T) {
	d, cid := jobFixture(t, 9)
	ctx := t.Context()
	cutoff := d.now().Add(time.Hour)
	for _, m := range []struct {
		body   string
		offset int64
	}{
		{"我喜欢爬山", -7 * 86400}, {"上次的聚餐", -7*86400 - 1}, {"下周再见", 0}, {"[[loomi:nudge]]", -600}, {"我的身份证号码", -100}} {
		jobMessage(t, d, cid, "a", m.body, cutoff.Unix()+m.offset)
	}
	gone := jobMessage(t, d, cid, "b", "撤回的文字", cutoff.Unix()-9)
	_, err := d.db.ExecContext(ctx, "UPDATE messages SET recalled_at=1 WHERE id=?", gone)
	must(t, err)
	must(t, d.RunBotJobs(ctx, nil))
	if jobCount(t, d, cid, "weekly") != 0 {
		t.Fatal("premature report")
	}
	d.now = func() time.Time { return cutoff }
	calls := 0
	provider := func(ctx context.Context, prompt string, _ []string) (string, error) {
		calls++
		if !strings.Contains(prompt, "喜欢爬山") || strings.Contains(prompt, "身份证") || strings.Contains(prompt, "上次的聚餐") || strings.Contains(prompt, "下周再见") || strings.Contains(prompt, "撤回的文字") {
			t.Fatal("unsafe weekly sample or wrong bounds")
		}
		// A second worker may run while this one waits for a provider.
		must(t, d.RunBotJobs(ctx, nil))
		return "", errors.New("offline")
	}
	must(t, d.RunBotJobs(ctx, provider))
	must(t, d.RunBotJobs(ctx, provider))
	reports, err := d.BotWeekly(ctx, "b", cid)
	must(t, err)
	if calls != 1 || jobCount(t, d, cid, "weekly") != 1 || len(reports) != 1 || !strings.Contains(reports[0].Body, "消息 3 条，其中想你 1 次") {
		t.Fatalf("weekly reports %+v, calls %d", reports, calls)
	}
	if _, err = d.BotWeekly(ctx, "a", "other"); !errors.Is(err, store.Forbidden) {
		t.Fatal("cross-pair access")
	}
	// A second week has one valid message. Model output is added to a fresh card only.
	d.now = func() time.Time { return cutoff.AddDate(0, 0, 7) }
	must(t, d.RunBotJobs(ctx, func(context.Context, string, []string) (string, error) { return "一起安排下一次散步吧", nil }))
	reports, err = d.BotWeekly(ctx, "a", cid)
	must(t, err)
	if len(reports) != 2 || !strings.Contains(reports[0].Body, "安排下一次") || !strings.Contains(reports[0].Body, "消息 1 条") {
		t.Fatal("incorrect history or bot counted as chat")
	}
}

func TestBotDigestDedup(t *testing.T) {
	d, cid := jobFixture(t, 20)
	ctx := t.Context()
	now := d.now()
	_, err := d.db.ExecContext(ctx, `INSERT INTO plaza_posts(id,couple_id,author_id,content_md,created_at) VALUES('p',?1,'a','不要回显',?2),('duplicate',?1,'a','已引用',?2)`, cid, now.Unix()-1)
	must(t, err)
	_, err = d.SendBotCard(ctx, nil, "a", cid, "already", store.BotCard{Kind: "reference", Title: "动态", Source: "post", SourceID: "duplicate"})
	must(t, err)
	must(t, d.RunBotJobs(ctx, nil))
	must(t, d.RunBotJobs(ctx, nil))
	var card string
	must(t, d.db.QueryRowContext(ctx, `SELECT bot_card FROM messages WHERE couple_id=? AND json_extract(bot_card,'$.kind')='digest'`, cid).Scan(&card))
	if jobCount(t, d, cid, "digest") != 1 || !strings.Contains(card, "动态 1") || strings.Contains(card, "不要回显") {
		t.Fatal(card)
	}
	d.now = func() time.Time { return now.AddDate(0, 0, 1) }
	must(t, d.RunBotJobs(ctx, nil))
	if jobCount(t, d, cid, "digest") != 1 {
		t.Fatal("empty daily summary")
	}
}

func TestBotProfilePrivacyAndIncrement(t *testing.T) {
	d, cid := jobFixture(t, 22)
	ctx := t.Context()
	now := d.now()
	jobMessage(t, d, cid, "a", "我喜欢逛博物馆", now.Unix()-30*86400)
	jobMessage(t, d, cid, "b", "我希望先听完再讨论", now.Unix()-120)
	jobMessage(t, d, cid, "b", "我喜欢收藏古书", now.Unix()-30*86400-1)
	jobMessage(t, d, cid, "b", "我喜欢把密码写下来", now.Unix()-100)
	_, err := d.SendBotCard(ctx, nil, "a", cid, "artificial", store.BotCard{Kind: "answer", Title: "AI回复", Body: "我喜欢唱歌"})
	must(t, err)
	calls := 0
	model := func(_ context.Context, prompt string, _ []string) (string, error) {
		if !strings.Contains(prompt, "仅选出") {
			return "", nil
		}
		calls++
		if strings.Contains(prompt, "密码") || strings.Contains(prompt, "收藏古书") || strings.Contains(prompt, "唱歌") {
			t.Fatal("unsafe prompt")
		}
		if calls > 1 && strings.Contains(prompt, "博物馆") {
			t.Fatal("historical evidence replayed")
		}
		return "1,2,1,999", nil
	}
	must(t, d.RunBotJobs(ctx, model))
	profiles, err := d.BotProfiles(ctx, "b", cid)
	must(t, err)
	if len(profiles) != 2 || calls != 1 {
		t.Fatalf("profiles %+v", profiles)
	}
	for _, p := range profiles {
		if p.Owner == "a" {
			if err = d.EditBotProfile(ctx, "b", cid, p.ID, "其他"); !errors.Is(err, store.Missing) {
				t.Fatal("edited another person's entry")
			}
			must(t, d.EditBotProfile(ctx, "a", cid, p.ID, ""))
		} else {
			if err = d.EditBotProfile(ctx, "b", cid, p.ID, "我的密码"); !errors.Is(err, store.Bad) {
				t.Fatal("unfiltered correction")
			}
			must(t, d.EditBotProfile(ctx, "b", cid, p.ID, "我更喜欢一起散步"))
		}
	}
	d.now = func() time.Time { return now.AddDate(0, 0, 1) }
	must(t, d.RunBotJobs(ctx, model))
	if calls != 1 {
		t.Fatal("ran without new evidence")
	}
	jobMessage(t, d, cid, "a", "我喜欢排球", d.now().Unix()+1)
	d.now = func() time.Time { return now.AddDate(0, 0, 2) }
	must(t, d.RunBotJobs(ctx, model))
	profiles, err = d.BotProfiles(ctx, "a", cid)
	must(t, err)
	if calls != 2 || len(profiles) != 2 || profiles[0].Text != "我更喜欢一起散步" || profiles[1].Text != "我喜欢排球" {
		t.Fatalf("incremental profiles %+v", profiles)
	}
	_, err = d.db.ExecContext(ctx, `UPDATE couples SET status='cooling_off' WHERE id=?`, cid)
	must(t, err)
	if _, err = d.BotProfiles(ctx, "a", cid); !errors.Is(err, store.Forbidden) {
		t.Fatal("cooling exposed profile")
	}
	_, err = d.db.ExecContext(ctx, `UPDATE couples SET status='archived' WHERE id=?`, cid)
	must(t, err)
	var n int
	must(t, d.db.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM bot_profiles)+(SELECT count(*) FROM bot_schedule)`).Scan(&n))
	if n != 0 {
		t.Fatal("archival cleanup")
	}
}

func TestBotJobInterruptedAndCooling(t *testing.T) {
	d, cid := jobFixture(t, 10)
	ctx := t.Context()
	now := d.now()
	jobMessage(t, d, cid, "a", "我们去骑车吧", now.Unix()-90)
	call, cancel := context.WithCancel(ctx)
	calls := 0
	provider := func(context.Context, string, []string) (string, error) {
		calls++
		cancel()
		return "", context.Canceled
	}
	if err := d.RunBotJobs(call, provider); !errors.Is(err, context.Canceled) {
		t.Fatal("lost cancellation")
	}
	d.now = func() time.Time { return now.Add(6 * time.Minute) }
	must(t, d.RunBotJobs(ctx, provider))
	if calls != 1 || jobCount(t, d, cid, "weekly") != 1 {
		t.Fatal("abandoned slot lost or duplicate paid call")
	}
	d.now = func() time.Time { return now.AddDate(0, 0, 7) }
	jobMessage(t, d, cid, "b", "一起散步", d.now().Unix()-80)
	must(t, d.RunBotJobs(ctx, func(context.Context, string, []string) (string, error) {
		_, err := d.db.ExecContext(ctx, "UPDATE couples SET status='cooling_off' WHERE id=?", cid)
		must(t, err)
		return "不应发出", nil
	}))
	if jobCount(t, d, cid, "weekly") != 1 {
		t.Fatal("issued after cooling")
	}
}

// Batch confirmations must not surface again in the evening event count.
func TestBotDigestBatchAccounting(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	at := d.now().Unix() - 300
	slot := &scheduledJob{cid: p.ID, jobSlot: jobSlot{kind: digestJob, end: at + 100}}
	must(t, d.tx(ctx, func(tx *sql.Tx) error {
		var key string
		if err := tx.QueryRowContext(ctx, "SELECT id FROM finance_transactions WHERE couple_id=? AND pool_type='shared'", p.ID).Scan(&key); err != nil {
			return err
		}
		if err := markBatchEntries(ctx, tx, p.ID, at, []string{key}); err != nil {
			return err
		}
		return slot.digest(ctx, tx)
	}))
	if slot.body != "" {
		t.Fatal("previously announced shared entry or personal entries included")
	}
}

func TestBotWeeklyWithdrawnAndTestMode(t *testing.T) {
	d, cid := jobFixture(t, 10)
	ctx := t.Context()
	_, err := d.db.ExecContext(ctx, "INSERT INTO finance_ai_test(user_id) VALUES('b')")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "UPDATE users SET nickname='小小糖果' WHERE id='a'")
	must(t, err)
	gone := jobMessage(t, d, cid, "b", "我喜欢唱歌", d.now().Unix()-5)
	jobMessage(t, d, cid, "a", "小小糖果留言啦", d.now().Unix()-4)
	must(t, d.RunBotJobs(ctx, nil))
	if jobCount(t, d, cid, "weekly") != 0 {
		t.Fatal("generated report in test mode")
	}
	_, err = d.db.ExecContext(ctx, "DELETE FROM finance_ai_test")
	must(t, err)
	calls := 0
	must(t, d.RunBotJobs(ctx, func(ctx context.Context, prompt string, _ []string) (string, error) {
		calls++
		if strings.Contains(prompt, "小小糖果") {
			t.Fatal("nickname exposed")
		}
		_, e := d.db.ExecContext(ctx, "UPDATE messages SET recalled_at=1 WHERE id=?", gone)
		must(t, e)
		return "你们可以尝试一起唱歌", nil
	}))
	reports, err := d.BotWeekly(ctx, "a", cid)
	must(t, err)
	if calls != 1 || len(reports) != 1 || strings.Contains(reports[0].Body, "唱歌") || !strings.Contains(reports[0].Body, "消息 1 条") {
		t.Fatal("late withdrawal not respected")
	}
}
