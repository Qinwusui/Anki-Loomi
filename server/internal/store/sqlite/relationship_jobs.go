package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// A slot is determined on the server. Late ticks use the scheduled cutoff,
// never a moving seven-day window and never two runs of the same task.
type jobKind string

const (
	weeklyJob    jobKind = "weekly"
	digestJob    jobKind = "digest"
	profileJob   jobKind = "profile"
	leaseSeconds int64   = 300
)

type jobSlot struct {
	kind jobKind
	end  int64
}

func dueSlots(now time.Time) []jobSlot {
	local := now.In(analysis.Beijing)
	var slots []jobSlot
	add := func(kind jobKind, hour int) {
		if local.Hour() >= hour {
			slots = append(slots, jobSlot{kind, midnight(now) + int64(hour*3600)})
		}
	}
	if local.Weekday() == time.Sunday {
		add(weeklyJob, 10)
	}
	add(digestJob, 20)
	add(profileJob, 22)
	return slots
}

// RunBotJobs claims the due pairs before calling the model, releases SQLite during
// inference and commits each history record and chat card in one transaction.
func (d *DB) RunBotJobs(ctx context.Context, generate func(context.Context, string, []string) (string, error)) error {
	var failures error
	for _, slot := range dueSlots(d.now()) {
		rows, err := list(ctx, d.db, `SELECT c.id FROM couples c LEFT JOIN bot_schedule j
 ON j.couple=c.id AND j.kind=? AND j.slot=? WHERE c.status='active' AND c.user_b_id IS NOT NULL AND c.created_at<=?
 AND (j.couple IS NULL OR (j.done=0 AND j.begun<=?))
 AND NOT EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id IN (c.user_a_id,c.user_b_id))`, slot.kind, slot.end, slot.end, d.now().Unix()-leaseSeconds)
		if err != nil {
			return errors.Join(failures, err)
		}
		if len(rows) > 0 {
			failures = errors.Join(failures, d.runDue(ctx, slot, rows, generate))
			if ctx.Err() != nil {
				return errors.Join(failures, ctx.Err())
			}
		}
	}
	return failures
}

// runDue bounds paid calls and keeps a slow model response from blocking all
// couples. Workers cannot outlive the parent ticker or its cancelable context.
func (d *DB) runDue(ctx context.Context, slot jobSlot, rows store.Rows, generate func(context.Context, string, []string) (string, error)) error {
	workers := min(4, len(rows))
	if slot.kind == digestJob {
		workers = 1
	}
	var wg sync.WaitGroup
	var mu sync.Mutex
	var failures error
	report := func(err error) {
		mu.Lock()
		defer mu.Unlock()
		failures = errors.Join(failures, fmt.Errorf("%s task: %w", slot.kind, err))
	}
	for i := range workers {
		wg.Go(func() {
			defer func() {
				if recover() != nil {
					report(errWorkerStopped)
				}
			}()
			for k := i; k < len(rows) && ctx.Err() == nil; k += workers {
				job := &scheduledJob{jobSlot: slot, cid: rows[k]["id"].(string)}
				if err := d.runSlot(ctx, job, generate); err != nil {
					report(err)
				}
			}
		})
	}
	wg.Wait()
	return failures
}

var errWorkerStopped = errors.New("scheduled job stopped unexpectedly")

type scheduledJob struct {
	jobSlot
	cid          string
	pair         store.Pair
	begun        int64
	recovered    bool
	body, prompt string
	evidence     []profileEvidence
	nicknames    [2]string
}

func (d *DB) runSlot(ctx context.Context, j *scheduledJob, generate func(context.Context, string, []string) (string, error)) error {
	err := d.tx(ctx, func(t *sql.Tx) error {
		if err := j.reserve(ctx, t, d.now().Unix()); err != nil || j.begun == 0 {
			return err
		}
		if err := d.prepareSlot(ctx, t, j); err != nil {
			return err
		}
		if j.prompt == "" {
			return d.finishSlot(ctx, t, j, "")
		}
		return nil
	})
	if err != nil || j.prompt == "" {
		return err
	}
	// Provider failure does not suppress a real statistical report. Never retry
	// an uncertain paid call after a crash or in a second maintenance process.
	var text string
	if generate != nil {
		call, cancel := context.WithTimeout(ctx, 25*time.Second)
		answer, e := generate(call, j.prompt, nil)
		cancel()
		if e == nil {
			text = j.anonymous(answer)
		}
	}
	if err = ctx.Err(); err != nil {
		return err
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		if err := j.verify(ctx, t); err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return nil
			}
			return err
		}
		// A withdrawal, change to a profile or a revised source while the model
		// was working invalidates its summary. Refresh statistics without a second call.
		if j.kind == weeklyJob {
			previous := j.prompt
			j.prompt = ""
			if err := d.weeklyInput(ctx, t, j); err != nil {
				return err
			}
			if previous != j.prompt {
				text = ""
			}
		}
		return d.finishSlot(ctx, t, j, text)
	})
}

// currentPair excludes test traffic even when a setting changes mid-generation.
func (j *scheduledJob) currentPair(ctx context.Context, t *sql.Tx) (store.Pair, error) {
	p := store.Pair{ID: j.cid, Status: "active"}
	err := t.QueryRowContext(ctx, `SELECT user_a_id,user_b_id,(SELECT nickname FROM users WHERE id=user_a_id),(SELECT nickname FROM users WHERE id=user_b_id) FROM couples WHERE id=? AND status='active'
 AND user_b_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id IN (user_a_id,user_b_id))`, j.cid).Scan(&p.A, &p.B, &j.nicknames[0], &j.nicknames[1])
	return p, err
}

// Drop a phrase if it identifies either member by their profile name.
func (j *scheduledJob) anonymous(text string) string {
	safe := aisafe.Text(text)
	for _, name := range j.nicknames {
		if name != "" && strings.Contains(strings.ToLower(safe), strings.ToLower(name)) {
			return ""
		}
	}
	return safe
}

func (j *scheduledJob) reserve(ctx context.Context, t *sql.Tx, now int64) error {
	pair, err := j.currentPair(ctx, t)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	j.pair = pair
	res, err := t.ExecContext(ctx, `INSERT OR IGNORE INTO bot_schedule(couple,kind,slot,begun) VALUES(?,?,?,?)`, j.cid, j.kind, j.end, now)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 1 {
		j.begun = now
		return nil
	}
	// An abandoned reservation acquires a new lease but must not repeat the AI request.
	res, err = t.ExecContext(ctx, `UPDATE bot_schedule SET begun=? WHERE couple=? AND kind=? AND slot=? AND done=0 AND begun<=?`, now, j.cid, j.kind, j.end, now-leaseSeconds)
	if err != nil {
		return err
	}
	n, err = res.RowsAffected()
	if err == nil && n == 1 {
		j.begun = now
		j.recovered = true
	}
	return err
}

func (j *scheduledJob) verify(ctx context.Context, t *sql.Tx) error {
	p, err := j.currentPair(ctx, t)
	if err != nil {
		return err
	}
	if p.A != j.pair.A || p.B != j.pair.B {
		return sql.ErrNoRows
	}
	var unit int
	return t.QueryRowContext(ctx, `SELECT 1 FROM bot_schedule WHERE couple=? AND kind=? AND slot=? AND begun=? AND done=0`, j.cid, j.kind, j.end, j.begun).Scan(&unit)
}

func (d *DB) prepareSlot(ctx context.Context, t *sql.Tx, j *scheduledJob) error {
	switch j.kind {
	case digestJob:
		return j.digest(ctx, t)
	case weeklyJob:
		return d.weeklyInput(ctx, t, j)
	case profileJob:
		return j.profileInput(ctx, t)
	}
	return store.Bad
}

func (d *DB) finishSlot(ctx context.Context, t *sql.Tx, j *scheduledJob, text string) error {
	var payload []byte
	done := 1
	if j.kind == profileJob {
		if j.recovered || (j.prompt != "" && text == "") {
			done = 2
		}
		if err := d.mergeProfiles(ctx, t, j, text); err != nil {
			return err
		}
	} else if j.body != "" {
		title := "今日共同动态"
		if j.kind == weeklyJob {
			title = "恋爱周报 · " + time.Unix(j.end, 0).In(analysis.Beijing).Format("2006.01.02")
			if text != "" && utf8.RuneCountInString(text) <= 220 && !strings.Contains(text, "[已隐藏]") {
				j.body += "\n\n" + text
			}
		}
		key := fmt.Sprintf("job:%s:%s:%d", j.cid, j.kind, j.end)
		if _, err := d.SendBotCard(ctx, t, j.pair.A, j.cid, key, store.BotCard{Bot: "ji", Kind: string(j.kind), Title: title, Body: j.body}); err != nil {
			return err
		}
		if j.kind == weeklyJob {
			raw, err := json.Marshal(store.BotReport{ID: id(), Title: title, Body: j.body, CreatedAt: j.end})
			if err != nil {
				return err
			}
			payload, err = crypto.Seal(d.key, key, raw)
			if err != nil {
				return err
			}
		}
	}
	return change(ctx, t, `UPDATE bot_schedule SET done=?,payload=? WHERE couple=? AND kind=? AND slot=? AND begun=? AND done=0`, done, payload, j.cid, j.kind, j.end, j.begun)
}

// jobAccess rechecks the active relationship, including when returning edited data.
func (d *DB) jobAccess(ctx context.Context, t *sql.Tx, uid, cid string) error {
	p, err := lookup(ctx, t, uid, d.now().Unix())
	if err != nil {
		return err
	}
	if p.Status != "active" || p.ID != cid || p.B == "" {
		return store.Forbidden
	}
	return nil
}

// BotWeekly returns the original card snapshots newest first. Merely viewing
// history never issues a provider request or mutates the chat read marker.
func (d *DB) BotWeekly(ctx context.Context, uid, cid string) ([]store.BotReport, error) {
	out := []store.BotReport{}
	err := d.tx(ctx, func(t *sql.Tx) error {
		if err := d.jobAccess(ctx, t, uid, cid); err != nil {
			return err
		}
		rows, err := list(ctx, t, `SELECT slot,payload FROM bot_schedule WHERE couple=? AND kind='weekly' AND done=1 AND payload IS NOT NULL ORDER BY slot DESC`, cid)
		if err != nil {
			return err
		}
		for _, row := range rows {
			key := fmt.Sprintf("job:%s:weekly:%d", cid, row["slot"])
			raw, err := crypto.Open(d.key, key, row["payload"].([]byte))
			if err != nil {
				return err
			}
			var x store.BotReport
			if err = json.Unmarshal(raw, &x); err != nil {
				return err
			}
			out = append(out, x)
		}
		return nil
	})
	return out, err
}
