// Package aitask defines recovery metadata shared by the AI features.
package aitask

import (
	"errors"
	"net/http"
)

// Status separates a definitive failure from an ambiguous transport outcome.
type Status string

const (
	Pending   Status = "pending"
	Done      Status = "done"
	Failed    Status = "failed"
	Unknown   Status = "unknown"
	Cancelled Status = "cancelled"
)

// Part represents one independently generated scope, without its prompt.
type Part struct {
	Scope    string   `json:"scope"`
	Status   Status   `json:"status"`
	Accounts []string `json:"accounts,omitempty"`
	ResultID string   `json:"result_id,omitempty"`
}

// Task is restricted to the initiator, relationship and mode.
type Task struct {
	ID      string `json:"request_id"`
	Feature string `json:"feature"`
	Month   string `json:"month,omitempty"`
	Parts   []Part `json:"parts"`
}

var (
	ErrRetry   = errors.New("generation can be retried")
	ErrUnknown = errors.New("generation outcome unknown")
)

// ResponseError excludes permanent rejections and ambiguous gateway failures.
func ResponseError(code int, provider error) error {
	switch code {
	case http.StatusTooManyRequests, http.StatusInternalServerError, http.StatusServiceUnavailable:
		return errors.Join(provider, ErrRetry)
	case http.StatusRequestTimeout, http.StatusGatewayTimeout, http.StatusBadGateway:
		return errors.Join(provider, ErrUnknown)
	}
	return provider
}
