package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"time"

	"com.anki.loomi/server/internal/aitask"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// taskOwner is always reconstructed from the authenticated session.
type taskOwner struct {
	uid, cid, domain string
	testing          bool
}

func (s reviewSession) owner() taskOwner { return taskOwner{s.uid, s.cid, "bill", s.state.Testing} }
func (s lifeSession) owner() taskOwner   { return taskOwner{s.uid, s.cid, "life", s.state.Testing} }

// requestID cannot be used as the original one-time consent.
func requestID(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

var errTaskCancelled = errors.New("已取消")

const taskTTL = 7 * 86400

// sealTask covers account identifiers and result references, never the source material.
func (d *DB) sealTask(x aitask.Task) ([]byte, error) {
	raw, err := json.Marshal(x)
	if err != nil {
		return nil, err
	}
	return crypto.Seal(d.key, "ai-request:"+x.ID, raw)
}

func (d *DB) createTask(ctx context.Context, t *sql.Tx, o taskOwner, x aitask.Task) error {
	var cancelled bool
	if err := t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM ai_cancellations WHERE id=? AND owner=? AND couple=? AND testing=? AND domain=? AND expires>?)", x.ID, o.uid, o.cid, o.testing, o.domain, d.now().Unix()).Scan(&cancelled); err != nil {
		return err
	}
	if cancelled {
		return errTaskCancelled
	}
	b, err := d.sealTask(x)
	if err != nil {
		return err
	}
	return exec(ctx, t, `INSERT INTO ai_requests(id,owner,couple,domain,testing,expires,payload)
 VALUES(?,?,?,?,?,?,?)`, x.ID, o.uid, o.cid, o.domain, o.testing, d.now().Unix()+taskTTL, b)
}

func (d *DB) saveTask(ctx context.Context, t *sql.Tx, x aitask.Task) error {
	b, err := d.sealTask(x)
	if err != nil {
		return err
	}
	return change(ctx, t, "UPDATE ai_requests SET payload=? WHERE id=?", b, x.ID)
}

// tasks returns a restricted inbox or an exact match, including acknowledged requests.
func (d *DB) tasks(ctx context.Context, t *sql.Tx, o taskOwner, key string) (out []aitask.Task, err error) {
	now := d.now().Unix()
	if err = exec(ctx, t, "DELETE FROM ai_requests WHERE expires<=?", now); err != nil {
		return nil, err
	}
	rows, err := t.QueryContext(ctx, `SELECT id,payload,expires FROM ai_requests WHERE owner=? AND couple=? AND domain=? AND testing=?
 AND ((?='' AND acknowledged=0) OR id=?) ORDER BY rowid DESC`, o.uid, o.cid, o.domain, o.testing, key, key)
	if err != nil {
		return nil, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var k string
		var data []byte
		var expires int64
		if err = rows.Scan(&k, &data, &expires); err != nil {
			return nil, err
		}
		raw, e := crypto.Open(d.key, "ai-request:"+k, data)
		if e != nil {
			return nil, e
		}
		var x aitask.Task
		if err = json.Unmarshal(raw, &x); err != nil {
			return nil, err
		}
		// Never recover work by replaying a model request after a crash.
		if now >= expires-taskTTL+taskLease {
			for i, p := range x.Parts {
				if p.Status == aitask.Pending {
					x.Parts[i].Status = aitask.Unknown
				}
			}
		}
		out = append(out, x)
	}
	return out, rows.Err()
}

// taskAction runs in the same transaction as the authorized snapshot.
func (d *DB) taskAction(ctx context.Context, t *sql.Tx, o taskOwner, action, key string) ([]aitask.Task, error) {
	switch action {
	case "status", "cancel", "ack":
		if key == "" {
			return nil, store.Bad
		}
	default:
		return d.tasks(ctx, t, o, "")
	}
	list, err := d.tasks(ctx, t, o, key)
	// The cancel POST may overtake a large confirmation upload. Keep only a
	// scoped tombstone until the corresponding preview is guaranteed to expire.
	if err == nil && len(list) == 0 && action == "cancel" {
		if len(key) != sha256.Size*2 {
			return nil, store.Bad
		}
		if _, e := hex.DecodeString(key); e != nil {
			return nil, store.Bad
		}
		return nil, exec(ctx, t, "INSERT OR IGNORE INTO ai_cancellations(id,owner,couple,testing,domain,expires) VALUES(?,?,?,?,?,?)", key, o.uid, o.cid, o.testing, o.domain, d.now().Unix()+consentTTL+1)
	}
	if err != nil || len(list) == 0 || action == "status" {
		return list, err
	}
	x := list[0]
	for i, p := range x.Parts {
		if p.Status != aitask.Pending {
			continue
		}
		if action == "ack" {
			return nil, store.Conflict
		}
		x.Parts[i].Status = aitask.Cancelled
	}
	if action == "ack" {
		return nil, change(ctx, t, "UPDATE ai_requests SET acknowledged=1 WHERE id=?", key)
	}
	if err = d.saveTask(ctx, t, x); err != nil {
		return nil, err
	}
	if cancel, ok := d.calls.Load(key); ok {
		cancel.(context.CancelFunc)()
	}
	return list, nil
}

// pendingTask serializes cancellation and result publication.
func (d *DB) pendingTask(ctx context.Context, t *sql.Tx, o taskOwner, key string, i int) (aitask.Task, error) {
	list, err := d.tasks(ctx, t, o, key)
	if err != nil {
		return aitask.Task{}, err
	}
	if len(list) != 1 || len(list[0].Parts) <= i || list[0].Parts[i].Status != aitask.Pending {
		return aitask.Task{}, context.Canceled
	}
	return list[0], nil
}

// Two sequential scopes can each take 25s + 30s cooldown + 25s.
const taskLease = 180

// runContext separates transport loss from explicit cancellation after admission.
// Work stays on the serving goroutine and has a hard deadline.
func (d *DB) runContext(parent context.Context, key string) (context.Context, func()) {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(parent), 170*time.Second)
	d.calls.Store(key, cancel)
	return ctx, func() { d.calls.Delete(key); cancel() }
}

func waitRetry(ctx context.Context) error {
	select {
	case <-time.After(30 * time.Second):
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// outcome never treats a timeout or lost response as a definite failure.
func outcome(err error) aitask.Status {
	switch {
	case err == nil:
		return aitask.Done
	case errors.Is(err, context.Canceled):
		return aitask.Cancelled
	case errors.Is(err, context.DeadlineExceeded) || errors.Is(err, aitask.ErrUnknown):
		return aitask.Unknown
	}
	return aitask.Failed
}
