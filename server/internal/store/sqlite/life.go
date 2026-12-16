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

	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// A signed preview is valid once, for ten minutes, for exactly the displayed
// material, login owner, relationship, test mode, billing key and quota window.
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
	var quota life.Quota
	for _, r := range rules {
		limit, err := s.quota(ctx, t, r)
		if err != nil {
			return in, err
		}
		s.state.Features = append(s.state.Features, limit)
		if r.key == q.Feature {
			selected = r
			quota = limit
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
	if !s.state.Enabled || !quota.Enabled {
		return in, errLifeOff
	}
	if quota.Remaining == 0 {
		return in, errLifeQuota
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
		s.state.Token = token
		s.state.Preview = in.text
		return in, nil
	}
	return in, s.reserve(ctx, t, selected, token)
}

// Life supports local operations without a live model. Only a successful
// confirmation reserves a call. There are no implicit retries.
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
		case "", "preview", "confirm":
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
		return err
	})
	if err != nil {
		for _, known := range []error{errLifeBusy, errLifeQuota, errLifeOff, errLifeConsent, errLifePreview, errLifeSource} {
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
	output, callErr := in.generate(ctx, q, model, photo)
	return d.finishLife(ctx, s, q, in, output, callErr)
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
	err := d.tx(ctx, func(t *sql.Tx) error {
		status := "done"
		if callErr != nil {
			status = "failed"
		}
		if err := change(ctx, t, `UPDATE life_calls SET status=?,input_tokens=?,output_tokens=? WHERE token=? AND status='pending'`, status, out.InputTokens, out.OutputTokens, q.Token); err != nil {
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
		sealed, e := d.sealLife(s.cid, x)
		if e != nil {
			return e
		}
		return exec(ctx, t, `INSERT INTO life_drafts(id,couple,owner,feature,testing,created,payload) VALUES(?,?,?,?,?,?,?)`, x.ID, s.cid, s.uid, x.Feature, s.state.Testing, x.CreatedAt, sealed)
	})
	if err != nil {
		return life.State{}, err
	}
	if parent.Err() != nil {
		return life.State{}, parent.Err()
	}
	state, err := d.Life(parent, s.uid, s.key, life.Request{}, nil, nil)
	switch {
	case discarded:
		state.Message = "权限发生变化，结果未保存，请刷新"
	case errors.Is(callErr, errLifeSource):
		state.Message = "照片暂不可用，请重新选择"
	case callErr != nil:
		state.Message = "生成失败，本次未扣次数，请稍后重新预览"
	}
	return state, err
}
