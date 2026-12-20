package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// quizScope binds both seats to current membership, never to client-supplied IDs.
type quizScope struct {
	*scope
	partner string
	active  bool
}

// sealedRound is private to the encrypted row. A skip removes the entire map.
type sealedRound struct {
	ID, Owner, Question string
	Kind                store.QuizKind
	Skipped             bool
	Answers             map[string]string
}

// view constructs a fresh projection so even the author cannot recover a locked answer.
func (s quizScope) view(r sealedRound) store.QuizRound {
	mine, other := r.Answers[s.uid], r.Answers[s.partner]
	v := store.QuizRound{ID: r.ID, Kind: r.Kind, Question: r.Question, Invited: r.Owner != s.uid, Phase: store.QuizOpen, Submitted: mine != ""}
	if r.Skipped {
		v.Phase = store.QuizSkipped
	} else if mine != "" && other != "" {
		v.Phase = store.QuizRevealed
		v.Answers = &store.QuizAnswers{Mine: mine, Partner: other}
	}
	return v
}

// load retrieves only this pair's recent rounds, authenticating the revision.
func (s quizScope) load(ctx context.Context) (int64, []sealedRound, error) {
	var revision int64
	var payload []byte
	err := s.t.QueryRowContext(ctx, "SELECT revision,payload FROM pair_quizzes WHERE couple=?", s.cid).Scan(&revision, &payload)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil, nil
	}
	if err != nil {
		return 0, nil, fmt.Errorf("read quiz: %w", err)
	}
	raw, err := crypto.Open(s.db.key, fmt.Sprintf("quiz:%s:%d", s.cid, revision), payload)
	if err != nil {
		return 0, nil, fmt.Errorf("open quiz: %w", err)
	}
	var rounds []sealedRound
	if err = json.Unmarshal(raw, &rounds); err != nil {
		return 0, nil, fmt.Errorf("decode quiz: %w", err)
	}
	return revision, rounds, nil
}

// save replaces the entire previous encrypted record, including skipped answers.
func (s quizScope) save(ctx context.Context, revision int64, rounds []sealedRound) error {
	raw, err := json.Marshal(rounds)
	if err != nil {
		return fmt.Errorf("encode quiz: %w", err)
	}
	payload, err := crypto.Seal(s.db.key, fmt.Sprintf("quiz:%s:%d", s.cid, revision), raw)
	if err != nil {
		return fmt.Errorf("seal quiz: %w", err)
	}
	return exec(ctx, s.t, `INSERT INTO pair_quizzes(couple,revision,payload) VALUES(?,?,?)
    ON CONFLICT(couple) DO UPDATE SET revision=excluded.revision,payload=excluded.payload`, s.cid, revision, payload)
}

// change admits a single open round. Only a fresh invitation needs an exact
// revision. A skip racing the first answer still closes that same round.
func (s quizScope) change(revision int64, rounds []sealedRound, q store.QuizRequest) ([]sealedRound, error) {
	open := len(rounds) > 0 && s.view(rounds[0]).Phase == store.QuizOpen
	if q.Action == store.QuizInvite {
		question := strings.TrimSpace(q.Question)
		if q.ID != "" || q.Answer != "" || question == "" || utf8.RuneCountInString(q.Question) > 160 ||
			(q.Kind != store.QuizMatch && q.Kind != store.QuizTruth && q.Kind != store.QuizDare) {
			return nil, store.Bad
		}
		if open || q.Revision != revision {
			return nil, store.Conflict
		}
		r := sealedRound{ID: uuid.NewString(), Owner: s.uid, Kind: q.Kind, Question: question, Answers: make(map[string]string)}
		return append([]sealedRound{r}, rounds[:min(len(rounds), 2)]...), nil
	}
	if q.Question != "" || q.Kind != "" || q.Revision != 0 || q.ID == "" ||
		(q.Action != store.QuizAnswer && q.Action != store.QuizSkip) {
		return nil, store.Bad
	}
	if !open || rounds[0].ID != q.ID {
		return nil, store.Conflict
	}
	r := &rounds[0]
	if q.Action == store.QuizSkip {
		if q.Answer != "" {
			return nil, store.Bad
		}
		r.Skipped, r.Answers = true, nil
	} else {
		answer := strings.TrimSpace(q.Answer)
		if answer == "" || utf8.RuneCountInString(q.Answer) > 240 {
			return nil, store.Bad
		}
		if r.Answers[s.uid] != "" {
			return nil, store.Conflict
		}
		r.Answers[s.uid] = answer
	}
	return rounds, nil
}

// Play authorizes reads and writes inside the same serialized membership transaction.
func (s quizScope) Play(ctx context.Context, q store.QuizRequest) (store.QuizBook, error) {
	if !s.active || q.Couple != s.cid || s.partner == "" || s.uid == s.partner || (!s.write && q.Action != store.QuizRead) {
		return store.QuizBook{}, store.Forbidden
	}
	if q.Action == store.QuizRead && q != (store.QuizRequest{Action: store.QuizRead, Couple: s.cid}) {
		return store.QuizBook{}, store.Bad
	}
	revision, rounds, err := s.load(ctx)
	if err != nil {
		return store.QuizBook{}, err
	}
	if q.Action != store.QuizRead {
		rounds, err = s.change(revision, rounds, q)
		if err != nil {
			return store.QuizBook{}, err
		}
		revision++
		if err = s.save(ctx, revision, rounds); err != nil {
			return store.QuizBook{}, err
		}
	}
	result := store.QuizBook{Couple: s.cid, Viewer: s.uid, Revision: revision, Rounds: make([]store.QuizRound, len(rounds))}
	for i, r := range rounds {
		result.Rounds[i] = s.view(r)
	}
	return result, nil
}
