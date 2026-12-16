package store

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
)

// FinanceAIKeyHash ties paid-service approval to the exact Gemini credential.
// An empty result can never authorize analysis.
func FinanceAIKeyHash(key string) string {
	if strings.TrimSpace(key) == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:])
}

// FinanceAIAccount exposes only what the admin needs to select a user.
type FinanceAIAccount struct {
	UserID   string `json:"user_id"`
	Email    string `json:"email"`
	TestMode bool   `json:"test_mode"`
}

// FinanceAIAdmin reports effective access without disclosing the key or its hash.
type FinanceAIAdmin struct {
	Enabled       bool               `json:"enabled"`
	KeyConfigured bool               `json:"key_configured"`
	Accounts      []FinanceAIAccount `json:"accounts"`
}
