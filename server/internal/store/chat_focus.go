package store

import "errors"

// ErrFocusLimit signals that the sender reached the UTC+8 daily invitation limit.
var ErrFocusLimit = errors.New("chat_invite_limit")

// FocusAction is validated by the pair transaction. Empty means read-only.
type FocusAction string

// FocusRequest never accepts a sender or recipient. At is Unix seconds (zero for permanent pins).
type FocusRequest struct {
	Couple  string      `json:"couple"`
	Action  FocusAction `json:"action"`
	Message string      `json:"message"`
	At      int64       `json:"at"`
}

// FocusView includes references and sequence numbers for original-message navigation.
type FocusView struct {
	Pins    Rows `json:"pins"`
	Invites Rows `json:"invites"`
	Muted   bool `json:"muted"`
}
