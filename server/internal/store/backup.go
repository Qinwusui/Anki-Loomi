package store

import "context"

// DraftHistory checks only the submitted identifiers under a verified pair transaction.
type DraftHistory interface {
	UnusedDrafts(ctx context.Context, kind string, ids []string) ([]string, error)
}

// DraftQuery carries no document, user-entered body or actor identity.
type DraftQuery struct {
	Couple string   `json:"couple"`
	Kind   string   `json:"kind"`
	IDs    []string `json:"ids"`
}

// DraftProof limits the response to the caller's own candidates.
type DraftProof struct {
	Couple string   `json:"couple"`
	Viewer string   `json:"viewer"`
	Kind   string   `json:"kind"`
	Unused []string `json:"unused"`
}
