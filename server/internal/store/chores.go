package store

import "context"

// Chores is available only within the current pair transaction.
type Chores interface {
	Chores(context.Context, *ChoreChange) (ChoreBook, bool, error)
}

// ChoreChange never accepts an actor, award, start date or balance from the client.
type ChoreChange struct {
	ID       string `json:"id"`
	Couple   string `json:"couple"`
	Revision int64  `json:"revision"`
	Action   string `json:"action"`
	Title    string `json:"title"`
	Zone     string `json:"zone"`
	Interval int    `json:"interval"`
	Points   int    `json:"points"`
	Date     string `json:"date"`
}

// ChoreBook contains only this pair's shared rotations, including closed history.
type ChoreBook struct {
	Couple string  `json:"couple"`
	Items  []Chore `json:"items"`
}

// Chore starts when the second member accepts. Pending proposals never alter Points.
type Chore struct {
	ID       string         `json:"id"`
	Owner    string         `json:"owner"`
	Revision int64          `json:"revision"`
	Title    string         `json:"title"`
	Zone     string         `json:"zone"`
	Interval int            `json:"interval"`
	Start    string         `json:"start"`
	End      string         `json:"end"`
	Points   int            `json:"points"`
	Rule     int64          `json:"rule"`
	Pending  *ChoreProposal `json:"pending,omitempty"`
	Swaps    []string       `json:"swaps,omitempty"`
	Entries  []ChoreEntry   `json:"entries,omitempty"`
}

// ChoreProposal is bound to a single version. Swap exchanges exactly two named dates.
type ChoreProposal struct {
	Action string `json:"action"`
	Actor  string `json:"actor"`
	Points int    `json:"points"`
	Date   string `json:"date"`
	Next   string `json:"next"`
}

// ChoreEntry preserves signed adjustments, the earning rule and the actual recording time.
// The source key is (couple, chore, revision). Date identifies the original duty.
type ChoreEntry struct {
	Revision int64  `json:"revision"`
	Date     string `json:"date"`
	Actor    string `json:"actor"`
	Action   string `json:"action"`
	At       int64  `json:"at"`
	Rule     int64  `json:"rule"`
	Points   int    `json:"points"`
	Delta    int    `json:"delta"`
}

// Earned returns this member's signed chore subtotal, including closed rotations.
// Future consumers must combine it with debits inside the same Within transaction.
func (book ChoreBook) Earned(uid string) int64 {
	var points int64
	for _, plan := range book.Items {
		for _, entry := range plan.Entries {
			if entry.Actor == uid {
				points += int64(entry.Delta)
			}
		}
	}
	return points
}
