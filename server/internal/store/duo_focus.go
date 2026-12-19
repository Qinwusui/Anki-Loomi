package store

import "context"

// DuoFocus operates only in the active pair transaction.
type DuoFocus interface {
	Focus(context.Context, DuoRequest) (DuoState, error)
}

// DuoAction identifies a command or a read-only projection.
type DuoAction string

const (
	DuoRead     DuoAction = "Read"
	DuoInvite   DuoAction = "Invite"
	DuoStart    DuoAction = "Start"
	DuoAccept   DuoAction = "Accept"
	DuoDecline  DuoAction = "Decline"
	DuoCancel   DuoAction = "Cancel"
	DuoStop     DuoAction = "Stop"
	DuoContinue DuoAction = "Continue"
	DuoMark     DuoAction = "Mark"
	DuoLocal    DuoAction = "Local"
)

// DuoRequest.Key binds an invitation to its generation, or a timer action to the caller's timer.
type DuoRequest struct {
	Couple   string    `json:"couple"`
	Action   DuoAction `json:"action"`
	Key      string    `json:"key"`
	Minutes  int       `json:"minutes"`
	Title    string    `json:"title"`
	Target   string    `json:"target"`
	Revision int64     `json:"revision"`
}

// DuoMode describes the caller's timer after a peer leaves.
type DuoMode string

const (
	Together DuoMode = "Together"
	Choice   DuoMode = "Choice"
	Solo     DuoMode = "Solo"
)

// FocusTimer is compatible with the original chat.focus projection.
type FocusTimer struct {
	ID      string `json:"id"`
	User    string `json:"user_id"`
	Title   string `json:"title"`
	EndsAt  int64  `json:"ends_at"`
	Active  int    `json:"active"`
	Created int64  `json:"created_at"`
}

// FocusOffer does not start a clock until accepted.
type FocusOffer struct {
	Sender  string `json:"sender"`
	Minutes int    `json:"minutes"`
	Title   string `json:"title"`
	Expires int64  `json:"expires"`
}

// FocusFinish is private to the caller. Local is an opaque binding with no habit text.
type FocusFinish struct {
	ID     string `json:"id"`
	End    int64  `json:"end"`
	Local  string `json:"local"`
	Marked bool   `json:"marked"`
}

// DuoState is the authoritative clock and the caller's latest completed session.
type DuoState struct {
	Couple   string       `json:"couple"`
	Now      int64        `json:"now"`
	Key      string       `json:"key"`
	Invite   *FocusOffer  `json:"invite,omitempty"`
	Active   []FocusTimer `json:"active"`
	Mode     DuoMode      `json:"mode"`
	Mine     string       `json:"mine"`
	Finished *FocusFinish `json:"finished,omitempty"`
}
