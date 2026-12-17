package sqlite

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"time"

	"com.anki.loomi/server/internal/aitask"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// A signed preview is valid once, for ten minutes, for exactly the displayed
// material, login owner, relationship, test mode, billing key and preview period.
func (d *DB) lifeSignature(s lifeSession, r rule, q life.Request, in lifeInput, nonce string) (string, error) {
	q.Action = ""
	q.Token = ""
	mac := hmac.New(sha256.New, d.key)
	err := json.NewEncoder(mac).Encode([]any{"life-v1", nonce, s.uid, s.cid, s.key, s.mine, s.partner, s.state.Testing, r.start(s.now), q, in.text, in.paths})
	return nonce + "." + hex.EncodeToString(mac.Sum(nil)), err
}

func (d *DB) authorizeLife(s lifeSession, r rule, q life.Request, in lifeInput) (string, error) {
	if q.Action == "preview" {
		return d.lifeSignature(s, r, q, in, strconv.FormatInt(s.now.Unix(), 10)+"-"+id())
	}
	nonce, _, ok := strings.Cut(q.Token, ".")
	raw, _, _ := strings.Cut(nonce, "-")
	stamp, e := strconv.ParseInt(raw, 10, 64)
	if !ok || e != nil || len(q.Token) > 160 || stamp > s.now.Unix() || stamp <= s.now.Unix()-600 {
		return "", errLifePreview
	}
	signature, e := d.lifeSignature(s, r, q, in, nonce)
	if e != nil {
		return "", e
	}
	if !hmac.Equal([]byte(signature), []byte(q.Token)) {
		return "", errLifePreview
	}
	return signature, nil
}

// snapshot applies the current policy on every refresh and every confirmation.
func (d *DB) snapshot(ctx context.Context, t *sql.Tx, s *lifeSession, q life.Request) (lifeInput, error) {
	var in lifeInput
	var selected rule
	var enabled bool
	for _, r := range rules {
		item := life.FeatureState{Feature: r.key, Label: r.name}
		if err := t.QueryRowContext(ctx, "SELECT enabled FROM life_policy WHERE feature=?", r.key).Scan(&item.Enabled); err != nil {
			return in, err
		}
		s.state.Features = append(s.state.Features, item)
		if r.key == q.Feature {
			selected = r
			enabled = item.Enabled
		}
	}
	var err error
	s.state.Drafts, err = d.history(ctx, t, *s, "")
	if err != nil {
		return in, err
	}
	index, err := s.index(ctx, t)
	if err != nil {
		return in, err
	}
	if q.Action != "preview" && q.Action != "confirm" {
		return in, nil
	}
	if selected.key == "" {
		return in, store.Bad
	}
	if !s.state.Enabled || !enabled {
		return in, errLifeOff
	}
	in, err = s.prepareLife(ctx, t, selected, q, index)
	if err != nil {
		return in, err
	}
	token, err := d.authorizeLife(*s, selected, q, in)
	if err != nil {
		return in, err
	}
	if q.Action == "preview" {
		s.state.RequestID = requestID(token)
		s.state.Token = token
		s.state.Preview = in.text
		return in, nil
	}
	if err = s.reserve(ctx, t, selected, token); err != nil {
		return in, err
	}
	s.state.RequestID = requestID(token)
	x := aitask.Task{ID: s.state.RequestID, Feature: string(q.Feature), Parts: []aitask.Part{{Scope: "life", Status: aitask.Pending}}}
	return in, d.createTask(ctx, t, s.owner(), x)
}

// Life supports local operations without a live model. Only a successful
// confirmation reserves a call. A definitive transient failure may be retried once.
func (d *DB) Life(ctx context.Context, uid, key string, q life.Request, model life.Generator, photo life.PhotoLoader) (life.State, error) {
	var s lifeSession
	var in lifeInput
	err := d.tx(ctx, func(t *sql.Tx) error {
		var err error
		s, err = d.openLife(ctx, t, uid, key)
		if err != nil {
			return err
		}
		switch q.Action {
		case "", "preview", "confirm", "status", "cancel", "ack":
		case "save", "favorite", "consent", "delete", "share":
			if err = d.changeLife(ctx, t, s, q); err != nil {
				return err
			}
			s, err = d.openLife(ctx, t, uid, key)
			if err != nil {
				return err
			}
		default:
			return store.Bad
		}
		in, err = d.snapshot(ctx, t, &s, q)
		if err == nil && q.Action != "confirm" {
			s.state.Tasks, err = d.taskAction(ctx, t, s.owner(), q.Action, q.RequestID)
			if q.Action == "cancel" && len(s.state.Tasks) == 0 {
				s.state.Message = "已记录取消请求"
			}
		}
		return err
	})
	if err != nil {
		for _, known := range []error{errTaskCancelled, errLifeBusy, errLifeOff, errLifeConsent, errLifePreview, errLifeSource} {
			if errors.Is(err, known) && s.state.Sources != nil {
				s.state.Message = known.Error()
				return s.state, nil
			}
		}
		return life.State{}, err
	}
	if q.Action != "confirm" {
		return s.state, nil
	}
	work, stop := d.runContext(ctx, s.state.RequestID)
	defer stop()
	check := func(retry bool) error {
		return d.tx(work, func(t *sql.Tx) error {
			if _, err := d.pendingTask(work, t, s.owner(), s.state.RequestID, 0); err != nil {
				return err
			}
			if !retry {
				return nil
			}
			current, err := d.openLife(work, t, uid, key)
			if err != nil {
				return err
			}
			// Recompute the signed preview to catch changes in consent, sources and mode.

			var selected rule
			for _, r := range rules {
				if r.key == q.Feature {
					selected = r
					break
				}
			}
			var enabled bool
			if err = t.QueryRowContext(work, "SELECT enabled FROM life_policy WHERE feature=?", q.Feature).Scan(&enabled); err != nil {
				return err
			}
			if !current.state.Enabled || !enabled {
				return errLifeOff
			}
			index, err := current.index(work, t)
			if err != nil {
				return err
			}
			fresh, err := current.prepareLife(work, t, selected, q, index)
			if err != nil {
				return err
			}
			_, err = d.authorizeLife(current, selected, q, fresh)
			return err
		})
	}
	var output life.Output
	callErr := check(false)
	if callErr == nil {
		output, callErr = in.generate(work, q, model, photo)
	}
	if errors.Is(callErr, aitask.ErrRetry) {
		// Preserve the first failure's original cooldown even if cancelled while waiting.
		settle, release := context.WithTimeout(context.WithoutCancel(work), 5*time.Second)
		err := d.tx(settle, func(t *sql.Tx) error {
			return change(settle, t, "UPDATE life_calls SET status='retrying',created=? WHERE token=? AND status='pending'", d.now().Unix(), q.Token)
		})
		release()
		if err != nil {
			return life.State{}, err
		}
		if callErr = d.waitRetry(work); callErr == nil {
			if callErr = check(true); callErr == nil {
				output, callErr = in.generate(work, q, model, photo)
			}
		}
	}
	return d.finishLife(work, s, q, in, output, callErr)
}

// generate loads immutable album files outside the SQL transaction.
func (in lifeInput) generate(ctx context.Context, q life.Request, model life.Generator, load life.PhotoLoader) (life.Output, error) {
	if model == nil {
		return life.Output{}, life.ErrProvider
	}
	images := make([]string, 0, len(in.paths)+len(q.Images))
	for _, path := range in.paths {
		if load == nil {
			return life.Output{}, errLifeSource
		}
		encoded, e := load(ctx, path)
		if e != nil {
			return life.Output{}, errLifeSource
		}
		images = append(images, encoded)
	}
	if err := ctx.Err(); err != nil {
		return life.Output{}, err
	}
	return model.Generate(ctx, q.Feature, in.text, append(images, q.Images...))
}

// finishLife always settles the reservation, even on client cancellation.
// Once the provider returns a valid result it counts toward usage. A subsequent
// permission change discards the result instead of publishing it in a new scope.
func (d *DB) finishLife(parent context.Context, s lifeSession, q life.Request, in lifeInput, out life.Output, callErr error) (life.State, error) {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(parent), 5*time.Second)
	defer cancel()
	var discarded bool
	var resultID string
	err := d.tx(ctx, func(t *sql.Tx) (err error) {
		task, e := d.pendingTask(ctx, t, s.owner(), s.state.RequestID, 0)
		if errors.Is(e, context.Canceled) {
			return exec(ctx, t, "UPDATE life_calls SET status=CASE WHEN status='retrying' THEN 'failed' ELSE 'cancelled' END WHERE token=?", q.Token)
		}
		if e != nil {
			return e
		}
		// Publish task status and draft together, or neither.
		defer func() {
			if err != nil {
				return
			}
			task.Parts[0].Status = outcome(callErr)
			if discarded {
				task.Parts[0].Status = aitask.Cancelled
			}
			task.Parts[0].ResultID = resultID
			err = d.saveTask(ctx, t, task)
		}()
		status := "done"
		if callErr != nil {
			status = "failed"
		}
		if err := change(ctx, t, `UPDATE life_calls SET status=?,input_tokens=?,output_tokens=?,created=? WHERE token=? AND status IN ('pending','retrying')`, status, out.InputTokens, out.OutputTokens, d.now().Unix(), q.Token); err != nil {
			return err
		}
		if callErr != nil {
			return nil
		}
		current, e := d.openLife(ctx, t, s.uid, s.key)
		if errors.Is(e, store.Forbidden) || errors.Is(e, sql.ErrNoRows) {
			discarded = true
			return nil
		}
		if e != nil {
			return e
		}
		var enabled bool
		if e = t.QueryRowContext(ctx, "SELECT enabled FROM life_policy WHERE feature=?", q.Feature).Scan(&enabled); e != nil {
			return e
		}
		if !enabled || !current.state.Enabled || current.cid != s.cid || current.state.Testing != s.state.Testing || current.mine != s.mine || current.partner != s.partner {
			discarded = true
			return nil
		}
		if out.Items == nil {
			out.Items = []life.Item{}
		}
		x := life.Draft{ID: id(), Output: out, CreatedAt: current.now.Unix(), Feature: q.Feature, Period: q.Period, Photos: in.photos}
		resultID = x.ID
		sealed, e := d.sealLife(s.cid, x)
		if e != nil {
			return e
		}
		return exec(ctx, t, `INSERT INTO life_drafts(id,couple,owner,feature,testing,created,payload) VALUES(?,?,?,?,?,?,?)`, x.ID, s.cid, s.uid, x.Feature, s.state.Testing, x.CreatedAt, sealed)
	})
	if err != nil {
		return life.State{}, err
	}

	state, err := d.Life(ctx, s.uid, s.key, life.Request{Action: "status", RequestID: s.state.RequestID}, nil, nil)
	state.RequestID = s.state.RequestID
	switch {
	case discarded:
		state.Message = "权限发生变化，结果未保存，请刷新"
	case errors.Is(callErr, context.Canceled):
		state.Message = "已取消"
	case outcome(callErr) == aitask.Unknown:
		state.Message = "结果暂不确定，请查看历史记录"
	case errors.Is(callErr, errLifeSource):
		state.Message = "照片暂不可用，请重新选择"
	case callErr != nil:
		state.Message = "生成失败，请稍后重新预览"
	}
	return state, err
}
