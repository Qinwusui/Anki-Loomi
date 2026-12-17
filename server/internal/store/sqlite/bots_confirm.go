package sqlite

import (
	"context"
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/bot"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/decision"
	"com.anki.loomi/server/internal/store"
)

// botConfirm handles exactly two user-confirmed mutations, never a model-supplied operation.
func (d *DB) botConfirm(ctx context.Context, s *botSession, out *bot.Result, next *botRecord, events *bot.Events) error {
	switch out.Draft.Kind {
	case "ledger":
		return d.botRecordEntries(ctx, s, out.Draft, events)
	case "decision":
		return d.botInvite(ctx, s, out, next, events)
	default:
		return store.Bad
	}
}

// botRecordEntries records the entire validated batch or none. An owner receives
// private success details over HTTP, never via the pair-wide message stream.
func (d *DB) botRecordEntries(ctx context.Context, s *botSession, draft *bot.Draft, events *bot.Events) error {
	if len(draft.Entries) == 0 || len(draft.Entries) > 12 {
		return store.Bad
	}
	var shared []string
	for _, e := range draft.Entries {
		if e.Type != "income" && e.Type != "expense" || e.Amount <= 0 || e.Amount > 99999999999 ||
			strings.TrimSpace(e.Category) == "" || utf8.RuneCountInString(e.Category) > 32 ||
			utf8.RuneCountInString(e.Note) > 200 || e.Occurred <= 0 || e.Occurred > s.now+86400 {
			return store.Bad
		}
		i := slices.IndexFunc(s.accounts, func(a bot.Account) bool { return a.ID == e.AccountID })
		if i < 0 {
			return store.Forbidden
		}
		rows, err := s.Transactions(ctx, &store.Transaction{AccountID: e.AccountID, TxType: e.Type, AmountCents: e.Amount, Category: e.Category, Note: e.Note, OccurredAt: e.Occurred})
		if err != nil {
			return err
		}
		if s.accounts[i].Pool == "shared" {
			shared = append(shared, rows[0]["id"].(string))
		}
	}
	events.Finance = true
	if len(shared) == 0 {
		return nil
	}
	card, err := sharedEntryCard(ctx, s.t, s.cid, s.now, shared)
	if err != nil {
		return err
	}
	_, err = d.SendBotCard(ctx, s.t, s.uid, s.cid, "entry:"+draft.ID, card)
	return err
}

// botInvite binds replacement consent to the exact round revision seen during
// first confirmation. A new vote or a different invitation requires confirmation again.
func (d *DB) botInvite(ctx context.Context, s *botSession, out *bot.Result, next *botRecord, events *bot.Events) error {
	draft := out.Draft
	_, old, _, err := d.readDecisions(ctx, s.t, s.uid, s.cid, 1)
	if err != nil {
		return err
	}
	r := old
	text, err := r.Apply(ctx, participant(s.pair, s.uid), decision.Request{
		Couple: s.cid, ID: old.ID, Version: old.Version, Action: "create", Title: draft.Title, Options: draft.Options,
	}, id(), s.now, nil)
	if err != nil {
		return err
	}
	if old.ID != "" && !old.Done {
		if !draft.Replace || s.current.ExpectedRound != old.ID || s.current.ExpectedVersion != old.Version {
			out.Status = "replace"
			draft.Replace = false
			draft.Version++
			next.ExpectedRound = old.ID
			next.ExpectedVersion = old.Version
			return nil
		}
		if err = change(ctx, s.t, "DELETE FROM decisions WHERE couple_id=? AND id=?", s.cid, old.ID); err != nil {
			return err
		}
	}
	row, err := s.botSay(ctx, text)
	if err != nil {
		return err
	}
	r.Invite = row["id"].(string)
	raw, err := json.Marshal(r)
	if err != nil {
		return fmt.Errorf("encode invited round: %w", err)
	}
	cipher, err := crypto.Seal(d.key, "decision:"+s.cid+":"+r.ID, raw)
	if err != nil {
		return fmt.Errorf("seal invited round: %w", err)
	}
	if err = exec(ctx, s.t, "INSERT INTO decisions(id,couple_id,payload) VALUES(?,?,?)", r.ID, s.cid, cipher); err != nil {
		return err
	}
	events.Messages = append(events.Messages, row)
	events.Decision = true
	return nil
}
