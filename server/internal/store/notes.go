package store

import "context"

// Desk belongs to the active pair transaction. No body is stored in chat or sent in an event.
type Desk interface {
	Notes(context.Context, DeskRequest) (DeskResult, error)
}

// DeskBody contains either text or strokes. Each point encodes x*1001+y on a 0..1000 grid.
type DeskBody struct {
	Text string  `json:"text,omitempty"`
	Ink  [][]int `json:"ink,omitempty"`
}

// DeskAction limits the supported protocol verbs. Unknown actions are rejected.
type DeskAction string

const (
	DeskList     DeskAction = "list"
	DeskRotate   DeskAction = "rotate"
	DeskSend     DeskAction = "send"
	DeskRemove   DeskAction = "remove"
	DeskWithdraw DeskAction = "withdraw"
	DeskNudge    DeskAction = "nudge"
)

// DeskRequest uses the same client ID across retries. Before is an exclusive descending cursor.
type DeskRequest struct {
	Couple string     `json:"couple"`
	Action DeskAction `json:"action"`
	ID     string     `json:"id,omitempty"`
	Before int64      `json:"before,omitempty"`
	DeskBody
}

// DeskNote remains visible in history after leaving the rotation.
type DeskNote struct {
	ID      string `json:"id"`
	Seq     int64  `json:"seq"`
	Sender  string `json:"sender"`
	Active  bool   `json:"active"`
	Created int64  `json:"created"`
	DeskBody
}

// DeskResult always returns a non-null list, including for acknowledged mutations.
type DeskResult struct {
	Couple string     `json:"couple"`
	Rows   []DeskNote `json:"rows"`
	More   bool       `json:"more"`
}
