package store

import "context"

// Boards runs all authorization, ordering and replay checks in the membership transaction.
type Boards interface {
	Apply(context.Context, BoardRequest) (BoardPage, error)
}

// BoardKind is the complete append-only protocol. Only Clear advances the drawing epoch.
type BoardKind string

const (
	BoardCreate BoardKind = "create"
	BoardDraw   BoardKind = "draw"
	BoardErase  BoardKind = "erase"
	BoardUndo   BoardKind = "undo"
	BoardAsk    BoardKind = "ask"
	BoardClear  BoardKind = "clear"
	BoardReject BoardKind = "reject"
)

// BoardOp creates a named board (optionally from Source at Base), edits ink or votes.
// ID survives retries. Epoch is the last clear sequence. Base pins consent to one exact revision.
type BoardOp struct {
	Kind   BoardKind `json:"kind"`
	ID     string    `json:"id"`
	Board  string    `json:"board"`
	Epoch  int64     `json:"epoch,omitempty"`
	Base   int64     `json:"base,omitempty"`
	Name   string    `json:"name,omitempty"`
	Source string    `json:"source,omitempty"`
	Target string    `json:"target,omitempty"`
	Color  int       `json:"color,omitempty"`
	Width  int       `json:"width,omitempty"`
	Points []int     `json:"points,omitempty"`
}

// BoardRequest without Op pages all boards after a contiguous per-pair cursor.
type BoardRequest struct {
	Couple string   `json:"couple"`
	After  int64    `json:"after"`
	Op     *BoardOp `json:"op,omitempty"`
}

// BoardRow attributes edits and votes exclusively to the authenticated session.
type BoardRow struct {
	Seq   int64   `json:"seq"`
	Actor string  `json:"actor"`
	Op    BoardOp `json:"op"`
}

// BoardPage uses the same stream for polling and write responses, including retries.
type BoardPage struct {
	Couple string     `json:"couple"`
	Rows   []BoardRow `json:"rows"`
	More   bool       `json:"more"`
}
