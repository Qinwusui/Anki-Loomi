package store

import "context"

// Quizzes uses the authenticated member of the current pair transaction.
type Quizzes interface {
	Play(context.Context, QuizRequest) (QuizBook, error)
}

// QuizAction distinguishes authenticated reads and the three write operations.
type QuizAction string

const (
	QuizRead   QuizAction = "Read"
	QuizInvite QuizAction = "Invite"
	QuizAnswer QuizAction = "Answer"
	QuizSkip   QuizAction = "Skip"
)

// QuizKind describes the shared prompt, including custom questions.
type QuizKind string

const (
	QuizMatch QuizKind = "Match"
	QuizTruth QuizKind = "Truth"
	QuizDare  QuizKind = "Dare"
)

// QuizRequest binds new invitations to a revision and later actions to an
// immutable round ID, so two independent answers may use the same snapshot.
type QuizRequest struct {
	Couple   string     `json:"couple"`
	Action   QuizAction `json:"action"`
	Revision int64      `json:"revision"`
	ID       string     `json:"id"`
	Kind     QuizKind   `json:"kind"`
	Question string     `json:"question"`
	Answer   string     `json:"answer"`
}

// QuizPhase marks both terminal outcomes. Neither can be reopened.
type QuizPhase string

const (
	QuizOpen     QuizPhase = "Open"
	QuizRevealed QuizPhase = "Revealed"
	QuizSkipped  QuizPhase = "Skipped"
)

// QuizAnswers is only constructed once both distinct players have submitted.
type QuizAnswers struct {
	Mine    string `json:"mine"`
	Partner string `json:"partner"`
}

// QuizRound never exposes a partial answer, including to its author.
type QuizRound struct {
	ID        string       `json:"id"`
	Kind      QuizKind     `json:"kind"`
	Question  string       `json:"question"`
	Invited   bool         `json:"invited"`
	Submitted bool         `json:"submitted"`
	Phase     QuizPhase    `json:"phase"`
	Answers   *QuizAnswers `json:"answers,omitempty"`
}

// QuizBook is a per-viewer projection of up to three most recent rounds.
type QuizBook struct {
	Couple   string      `json:"couple"`
	Viewer   string      `json:"viewer"`
	Revision int64       `json:"revision"`
	Rounds   []QuizRound `json:"rounds"`
}
