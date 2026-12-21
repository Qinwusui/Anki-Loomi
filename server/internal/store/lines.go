package store

import "context"

// Lines only operates inside the current pair's transaction.
type Lines interface {
	Play(context.Context, LineRequest) (LineBook, error)
}

// LineKind determines the board size, win length and coordinate bounds.
type LineKind string

const (
	LineThree LineKind = "Three"
	LineFive  LineKind = "Five"
)

// LineMode describes how the two members plan to follow changes.
type LineMode string

const (
	LineAsync LineMode = "Async"
	LineLive  LineMode = "Live"
)

// LinePhase closes a game on a win, full board, resignation or closed invite.
type LinePhase string

const (
	LineInvited        LinePhase = "Invited"
	LineClosed         LinePhase = "Closed"
	LinePlaying        LinePhase = "Playing"
	LineFirstWon       LinePhase = "FirstWon"
	LineSecondWon      LinePhase = "SecondWon"
	LineDraw           LinePhase = "Draw"
	LineFirstResigned  LinePhase = "FirstResigned"
	LineSecondResigned LinePhase = "SecondResigned"
)

// LineAction separates decisions on the invitation from those on a takeback.
type LineAction string

const (
	LineRead     LineAction = "Read"
	LineInvite   LineAction = "Invite"
	LineAccept   LineAction = "Accept"
	LineDecline  LineAction = "Decline"
	LineCancel   LineAction = "Cancel"
	LinePlay     LineAction = "Play"
	LineUndo     LineAction = "Undo"
	LineApprove  LineAction = "Approve"
	LineReject   LineAction = "Reject"
	LineWithdraw LineAction = "Withdraw"
	LineResign   LineAction = "Resign"
)

// LineRequest binds every decision to a pair-wide revision. Cell zero is valid.
type LineRequest struct {
	Couple   string     `json:"couple"`
	Action   LineAction `json:"action"`
	Revision int64      `json:"revision"`
	ID       string     `json:"id"`
	Kind     LineKind   `json:"kind"`
	Mode     LineMode   `json:"mode"`
	Cell     *int       `json:"cell"`
}

// LineRound is projected for one viewer. Undo is the requesting side (true
// for the first player), absent while there is no pending request.
type LineRound struct {
	ID    string    `json:"id"`
	Kind  LineKind  `json:"kind"`
	Mode  LineMode  `json:"mode"`
	Phase LinePhase `json:"phase"`
	First bool      `json:"first"`
	Moves []int     `json:"moves"`
	Undo  *bool     `json:"undo,omitempty"`
}

// LineBook retains the previous finish so the other player can still see it
// if the winner immediately sends another invitation.
type LineBook struct {
	Couple   string     `json:"couple"`
	Viewer   string     `json:"viewer"`
	Revision int64      `json:"revision"`
	Round    *LineRound `json:"round,omitempty"`
	Previous *LineRound `json:"previous,omitempty"`
}

// LineResult replays a bounded row-major history, rejecting every move after
// a win. Five uses freestyle rules (five or more contiguous stones).
func LineResult(kind LineKind, moves []int) (LinePhase, error) {
	size, target := 3, 3
	switch kind {
	case LineFive:
		size, target = 15, 5
	case LineThree:
	default:
		return "", Bad
	}
	var board [225]int
	for turn, cell := range moves {
		if cell < 0 || cell >= size*size || board[cell] != 0 {
			return "", Bad
		}
		side := turn%2 + 1
		board[cell] = side
		for _, delta := range [4][2]int{{0, 1}, {1, 0}, {1, 1}, {1, -1}} {
			count := 1
			for _, sign := range []int{-1, 1} {
				row, col := cell/size, cell%size
				for {
					row += sign * delta[0]
					col += sign * delta[1]
					if row < 0 || row >= size || col < 0 || col >= size || board[row*size+col] != side {
						break
					}
					count++
				}
			}
			if count >= target {
				if turn != len(moves)-1 {
					return "", Bad
				}
				if side == 1 {
					return LineFirstWon, nil
				}
				return LineSecondWon, nil
			}
		}
	}
	if len(moves) == size*size {
		return LineDraw, nil
	}
	return LinePlaying, nil
}

// Apply validates a change against the viewer's seat. The caller checks the
// revision and round ID before applying and discards the result on error.
func (r *LineRound) Apply(q LineRequest) error {
	if (q.Action == LinePlay) != (q.Cell != nil) || q.Mode != "" || q.Kind != "" {
		return Bad
	}
	switch q.Action {
	case LineAccept, LineDecline, LineCancel:
		if r.Phase != LineInvited || r.First != (q.Action == LineCancel) {
			return Conflict
		}
		r.Phase = LineClosed
		if q.Action == LineAccept {
			r.Phase = LinePlaying
		}
		return nil
	case LinePlay, LineUndo, LineApprove, LineReject, LineWithdraw, LineResign:
		if r.Phase != LinePlaying {
			return Conflict
		}
	default:
		return Bad
	}
	n := len(r.Moves)
	switch q.Action {
	case LinePlay:
		if r.Undo != nil || r.First != (n%2 == 0) {
			return Conflict
		}
		for _, cell := range r.Moves {
			if cell == *q.Cell {
				return Conflict
			}
		}
		moves := append(r.Moves, *q.Cell)
		phase, err := LineResult(r.Kind, moves)
		if err != nil {
			return err
		}
		r.Moves, r.Phase = moves, phase
	case LineUndo:
		if r.Undo != nil || n == 0 || (!r.First && n < 2) {
			return Conflict
		}
		side := r.First
		r.Undo = &side
	case LineApprove, LineReject, LineWithdraw:
		if r.Undo == nil || (*r.Undo == r.First) != (q.Action == LineWithdraw) {
			return Conflict
		}
		if q.Action == LineApprove {
			// The requester may have played last or the other player may have replied.
			last := n - 1
			if *r.Undo != (last%2 == 0) {
				last--
			}
			if last < 0 {
				return Conflict
			}
			r.Moves = r.Moves[:last]
		}
		r.Undo = nil
	case LineResign:
		r.Undo = nil
		r.Phase = LineSecondResigned
		if r.First {
			r.Phase = LineFirstResigned
		}
	default:
		return Bad
	}
	return nil
}
