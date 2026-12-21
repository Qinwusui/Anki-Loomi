package store

import "context"

// Moments is scoped to the current member transaction. The partner comes from the pair lookup.
type Moments interface {
	ApplyMoment(ctx context.Context, q MomentRequest) (MomentResult, error)
}

// MomentAction keeps status writes separate from ephemeral delivery.
type MomentAction string

const (
	MomentGet     MomentAction = "get"
	MomentShare   MomentAction = "share"
	MomentClear   MomentAction = "clear"
	MomentReceive MomentAction = "receive"
	MomentPat     MomentAction = "pat"
	MomentClaim   MomentAction = "claim"
)

// MomentRequest deliberately has no target or author field.
type MomentRequest struct {
	Couple  string       `json:"couple"`
	Action  MomentAction `json:"action"`
	Mood    string       `json:"mood,omitempty"`
	Company string       `json:"company,omitempty"`
	Hours   int          `json:"hours,omitempty"`
	Enabled *bool        `json:"enabled,omitempty"`
	Ticket  string       `json:"ticket,omitempty"`
}

// Moment is the encrypted projection, with a server-assigned Unix deadline.
type Moment struct {
	Mood    string `json:"mood"`
	Company string `json:"company"`
	Expires int64  `json:"expires"`
}

// PatResult never describes actual vibration, which depends on receiver system settings.
type PatResult string

const (
	PatUnavailable PatResult = "unavailable"
	PatLimited     PatResult = "limited"
	PatSubmitted   PatResult = "submitted"
	PatAccepted    PatResult = "accepted"
)

// MomentResult keeps the one-time ticket out of HTTP responses and ordinary status reads.
type MomentResult struct {
	Couple     string    `json:"couple"`
	Now        int64     `json:"now"`
	Mine       *Moment   `json:"mine,omitempty"`
	Partner    *Moment   `json:"partner,omitempty"`
	Receiving  bool      `json:"receiving"`
	Pat        PatResult `json:"pat,omitempty"`
	PatExpires int64     `json:"pat_expires,omitempty"`
	Ticket     string    `json:"-"`
}
