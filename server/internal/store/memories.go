package store

import "context"

// Memories applies one operation within a verified pair transaction.
type Memories interface {
	Apply(context.Context, MemoryRequest) (MemoryPage, error)
}

// MemoryAction keeps the personal source check separate from operations on shared copies.
type MemoryAction string

const (
	MemoryList    MemoryAction = "List"
	MemoryVerify  MemoryAction = "Verify"
	MemoryPropose MemoryAction = "Propose"
	MemoryAccept  MemoryAction = "Accept"
	MemoryRevoke  MemoryAction = "Revoke"
)

// MemoryRequest uses a message id only for Verify. Proposals always have a fresh UUID.
type MemoryRequest struct {
	Couple string       `json:"couple"`
	Action MemoryAction `json:"action"`
	ID     string       `json:"id,omitempty"`
	Value  *MemoryValue `json:"value,omitempty"`
}

// MemoryValue is the entire shareable projection. Until is exclusive Unix seconds, zero means indefinite.
type MemoryValue struct {
	Kind  string `json:"kind"`
	Text  string `json:"text"`
	Until int64  `json:"until,omitempty"`
}

// MemorySuggestion references only the authenticated author's still accessible message.
type MemorySuggestion struct {
	ID    string      `json:"id"`
	At    int64       `json:"at"`
	Value MemoryValue `json:"value"`
}

// SharedMemory is immutable. A correction requires a new pair of confirmations.
type SharedMemory struct {
	ID       string      `json:"id"`
	Mine     bool        `json:"mine"`
	Accepted bool        `json:"accepted"`
	Value    MemoryValue `json:"value"`
}

// MemoryPage binds private suggestions and separately confirmed copies to this viewer.
type MemoryPage struct {
	Couple      string             `json:"couple"`
	Viewer      string             `json:"viewer"`
	Suggestions []MemorySuggestion `json:"suggestions"`
	Shared      []SharedMemory     `json:"shared"`
}
