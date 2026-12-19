package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// Only the live encrypted slot can contain an unconfirmed proposal. The operation
// journal stores a fingerprint and version, never canceled proposals or receipt images.
type botRecord struct {
	Digest          [32]byte
	Result          bot.Result
	ExpectedRound   string
	ExpectedVersion int
}

const currentBotDraft = "current"

// botSession is rebuilt in each transaction, including after model work returns.
type botSession struct {
	scope
	pair     store.Pair
	accounts []bot.Account
	enabled  bool
	current  botRecord
	sources  botSources
}

func (d *DB) botSession(ctx context.Context, t *sql.Tx, uid, cid, keyHash string) (botSession, error) {
	p, err := d.cardPair(ctx, t, uid, cid)
	if err != nil {
		return botSession{}, err
	}
	s := botSession{scope: scope{t: t, uid: uid, cid: cid, now: d.now().Unix(), write: true}, pair: p}
	var testing bool
	err = t.QueryRowContext(ctx, `SELECT enabled=1 AND key_hash<>'' AND key_hash=?,
 EXISTS(SELECT 1 FROM finance_ai_test WHERE user_id IN (?,?)) FROM finance_ai_config WHERE id=1`, keyHash, p.A, p.B).Scan(&s.enabled, &testing)
	if err != nil {
		return s, err
	}
	if testing {
		return s, store.Forbidden
	}
	rows, err := list(ctx, t, accounts+" AND (owner_user_id IS NULL OR owner_user_id=?) ORDER BY rowid", cid, uid)
	if err != nil {
		return s, err
	}
	for _, r := range rows {
		s.accounts = append(s.accounts, bot.Account{ID: r["id"].(string), Name: r["name"].(string), Pool: r["pool_type"].(string), Currency: r["currency"].(string)})
	}
	if err = exec(ctx, t, "DELETE FROM bot_commands WHERE couple=? AND owner=? AND created<=?", cid, uid, s.now-taskTTL); err != nil {
		return s, err
	}
	s.current, _, err = s.record(ctx, d.key, currentBotDraft)
	return s, err
}

func (s botSession) aad(id string) string { return "bot:" + s.cid + ":" + s.uid + ":" + id }

func (s botSession) record(ctx context.Context, key []byte, id string) (botRecord, bool, error) {
	var out botRecord
	var sealed []byte
	err := s.t.QueryRowContext(ctx, "SELECT payload FROM bot_commands WHERE couple=? AND owner=? AND id=?", s.cid, s.uid, id).Scan(&sealed)
	if errors.Is(err, sql.ErrNoRows) {
		return out, false, nil
	}
	if err != nil {
		return out, false, err
	}
	plain, err := crypto.Open(key, s.aad(id), sealed)
	if err != nil {
		return out, false, fmt.Errorf("open bot command: %w", err)
	}
	if err = json.Unmarshal(plain, &out); err != nil {
		return out, false, fmt.Errorf("decode bot command: %w", err)
	}
	return out, true, nil
}

func (s botSession) save(ctx context.Context, key []byte, id string, r botRecord) error {
	raw, err := json.Marshal(r)
	if err != nil {
		return fmt.Errorf("encode bot command: %w", err)
	}
	sealed, err := crypto.Seal(key, s.aad(id), raw)
	if err != nil {
		return fmt.Errorf("seal bot command: %w", err)
	}
	return exec(ctx, s.t, "INSERT INTO bot_commands(couple,owner,id,created,payload) VALUES(?,?,?,?,?)", s.cid, s.uid, id, s.now, sealed)
}

func sameDraft(a, b *bot.Draft) bool {
	return a != nil && b != nil && a.Kind == b.Kind && a.ID == b.ID && a.Version == b.Version
}

// retry checks the complete request, not just its UUID. A replay never revives
// an edited/canceled draft and never generates another WS notification.
func (s botSession) retry(ctx context.Context, key []byte, q bot.Request, digest [32]byte) (bot.Result, bool, error) {
	old, ok, err := s.record(ctx, key, q.ID)
	if err != nil || !ok {
		return bot.Result{}, false, err
	}
	if old.Digest != digest {
		return bot.Result{}, false, store.Conflict
	}
	if old.Result.Status == "draft" || old.Result.Status == "replace" {
		if !sameDraft(old.Result.Draft, s.current.Result.Draft) {
			return bot.Result{}, false, store.Conflict
		}
		old.Result = s.current.Result
	}
	old.Result.Accounts = s.accounts
	return old.Result, true, nil
}

// BotCommand keeps provider I/O outside SQLite. Both passes recheck the
// relationship, device-visible writable accounts, draft version and idempotency key.
func (d *DB) BotCommand(ctx context.Context, uid, keyHash string, q bot.Request, generate bot.Generate) (bot.Result, bot.Events, error) {
	var out bot.Result
	var events bot.Events
	if q.Action != "" {
		if err := q.Validate(); err != nil {
			return out, events, err
		}
	}
	data, err := json.Marshal(q)
	if err != nil {
		return out, events, fmt.Errorf("encode bot request: %w", err)
	}
	digest := sha256.Sum256(data)
	var state botSession
	var cached bool
	var mask pairMask
	intent, actor, text := q.Resolve()
	err = d.tx(ctx, func(t *sql.Tx) error {
		s, err := d.botSession(ctx, t, uid, q.Couple, keyHash)
		if err != nil {
			return err
		}
		state = s
		if q.Action == "consult" {
			if err = s.canConsult(ctx); err != nil {
				return err
			}
		}
		if s.enabled && (q.Action == "ask" || q.Action == "rewrite" || q.Action == "consult") {
			if mask, err = maskForPair(ctx, t, q.Couple); err != nil {
				return err
			}
		}
		if q.Action == "" {
			out = s.current.Result
			out.Accounts = s.accounts
			if out.Status == "" {
				out.Status = "idle"
			}
			return nil
		}
		out, cached, err = s.retry(ctx, d.key, q, digest)
		if err != nil || cached {
			return err
		}
		if q.PrivateAction() && q.Action != "revise" {
			switch q.Action {
			case "stage":
				if s.current.Result.Draft != nil {
					return store.Conflict
				}
				out, err = s.stage(q)
			case "read":
				if q.Filter != nil {
					out.Status, out.Bot = "answered", "zhang"
					out.Answer, err = s.privateLedger(ctx, *q.Filter)
				}
			}
			return err
		}
		if q.Action == "ask" {
			if (intent == bot.Ledger || intent == bot.Decision) && s.current.Result.Draft != nil {
				return store.Conflict
			}
		} else {
			if !sameDraft(s.current.Result.Draft, q.Draft) {
				return store.Conflict
			}
			actor = s.current.Result.Bot
		}
		return nil
	})
	if err != nil || cached || q.Action == "" {
		return out, events, err
	}
	if !state.enabled {
		generate = nil
	}
	if out.Status == "" {
		out = bot.Result{Bot: actor}
	}
	var answer string
	switch q.Action {
	case "read":
		if q.Filter == nil {
			switch intent {
			case bot.Duration, bot.Anniversary, bot.Wishes, bot.Decisions, bot.Balance:
				out.Status = "answered"
				out.Answer, err = d.botAnswer(ctx, &state, intent, actor, text, nil, mask)
			default:
				return bot.Result{}, events, store.Bad
			}
		}
	case "consult":
		out.Status = "answered"
		out.Answer, err = consult(ctx, q.Text, generate, mask)
	case "revise":
		local := q
		local.Action = "rewrite"
		out.Status = "draft"
		out.Draft, err = bot.Propose(ctx, local, state.accounts, d.now(), nil, mask.text)
	case "stage", "share":
		// Stage was checked with the first account snapshot. Sharing resolves
		// the encrypted answer only in the publication transaction.
	case "ask", "rewrite":
		if q.Action == "rewrite" || intent == bot.Ledger || intent == bot.Decision {
			out.Status = "draft"
			out.Draft, err = bot.Propose(ctx, q, state.accounts, d.now(), generate, mask.text)
		} else {
			out.Status = "answered"
			answer, err = d.botAnswer(ctx, &state, intent, actor, text, generate, mask)
		}
	case "cancel":
		out.Status = "cancelled"
	case "confirm":
		out.Status = "success"
		out.Draft = q.Draft
	}
	if err != nil {
		return bot.Result{}, events, err
	}
	err = d.tx(ctx, func(t *sql.Tx) error {
		s, e := d.botSession(ctx, t, uid, q.Couple, keyHash)
		if e != nil {
			return e
		}
		if q.Action == "consult" {
			if e = s.canConsult(ctx); e != nil {
				return e
			}
		}
		if prior, ok, e := s.retry(ctx, d.key, q, digest); ok || e != nil {
			out = prior
			return e
		}
		if state.enabled && !s.enabled && (q.Action == "ask" || q.Action == "rewrite" || q.Action == "consult") {
			return store.Conflict
		}
		events.Pair = s.pair
		next := botRecord{}
		if q.PrivateAction() && q.Action != "revise" {
			switch q.Action {
			case "stage":
				if s.current.Result.Draft != nil {
					return store.Conflict
				}
				if out, e = s.stage(q); e != nil {
					return e
				}
			case "share":
				source, found, err := s.record(ctx, d.key, q.Source)
				if err != nil {
					return err
				}
				if !found || source.Result.Status != "answered" || source.Result.Answer == "" {
					return store.Conflict
				}
				row, err := s.botSay(ctx, "助手结果 · "+source.Result.Answer)
				if err != nil {
					return err
				}
				events.Messages = append(events.Messages, row)
				out.Status = "answered"
			}
		} else if q.Action == "ask" {
			if out.Draft != nil && s.current.Result.Draft != nil {
				return store.Conflict
			}
			row, e := s.botSay(ctx, strings.TrimSpace(q.Text))
			if e != nil {
				return e
			}
			events.Messages = append(events.Messages, row)
			if out.Status == "answered" {
				// Recheck the actual inputs in the publication transaction. Never replay a paid call.
				valid, err := d.sourcesCurrent(ctx, t, s.cid, state.sources)
				if err != nil {
					return err
				}
				if !valid {
					answer = "参考素材已撤回或更改，本次回答已丢弃。请重新提问。"
				}
				if _, e = d.SendBotCard(ctx, t, uid, s.cid, s.aad(q.ID), store.BotCard{Bot: actor, Kind: "answer", Title: botTitle(intent), Body: answer}); e != nil {
					return e
				}
			}
		} else {
			if !sameDraft(s.current.Result.Draft, q.Draft) {
				return store.Conflict
			}
			if q.Action == "confirm" {
				if e = d.botConfirm(ctx, &s, &out, &next, &events); e != nil {
					return e
				}
			}
		}
		if out.Status != "answered" {
			if e = exec(ctx, t, "DELETE FROM bot_commands WHERE couple=? AND owner=? AND id=?", s.cid, uid, currentBotDraft); e != nil {
				return e
			}
			if out.Status == "draft" || out.Status == "replace" {
				next.Result = out
				if e = s.save(ctx, d.key, currentBotDraft, next); e != nil {
					return e
				}
			}
		}
		replay := botRecord{Digest: digest, Result: out}
		if (out.Status == "draft" || out.Status == "replace") && out.Draft != nil {
			replay.Result.Draft = &bot.Draft{ID: out.Draft.ID, Kind: out.Draft.Kind, Version: out.Draft.Version}
		}
		out.Accounts = s.accounts
		return s.save(ctx, d.key, q.ID, replay)
	})
	if err != nil {
		return bot.Result{}, bot.Events{}, err
	}
	return out, events, nil
}

// botSay creates a normal authored question or invitation with its own UUIDv7.
func (s botSession) botSay(ctx context.Context, text string) (store.Row, error) {
	client, err := uuid.NewV7()
	if err != nil {
		return nil, fmt.Errorf("bot message id: %w", err)
	}
	row, _, err := s.Send(ctx, store.Message{ClientMsgID: client.String(), MsgType: "text", ContentMD: text})
	return row, err
}
