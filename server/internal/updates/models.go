// Package updates defines the signed artifact lifecycle and rollout decisions.
package updates

import (
	"crypto/sha256"
	"encoding/binary"
	"slices"
	"strings"

	"github.com/google/uuid"
)

// Status separates temporary pauses from irreversible withdrawals.
type Status string

const (
	Draft     Status = "draft"
	Published Status = "published"
	Paused    Status = "paused"
	Withdrawn Status = "withdrawn"
)

// Rollout combines additive account/device exceptions with a stable percentage.
type Rollout struct {
	Percent  int      `json:"percent"`
	Devices  []string `json:"devices"`
	Accounts []string `json:"accounts"`
	// These transient acknowledgements apply only to the requested transition.
	Expand bool `json:"-"`
	Resume bool `json:"-"`
}

// ValidID accepts only canonical installation and account UUIDs.
func ValidID(s string) bool {
	u, err := uuid.Parse(s)
	return err == nil && u != uuid.Nil && u.String() == s
}

// Valid bounds rollout changes and rejects malformed identifiers.
func (r Rollout) Valid() bool {
	for _, ids := range [][]string{r.Devices, r.Accounts} {
		for _, id := range ids {
			if !ValidID(id) {
				return false
			}
		}
	}
	return r.Percent >= 0 && r.Percent <= 100
}

// Includes keeps the same devices as the percentage grows.
func (r Rollout) Includes(device, account string) bool {
	hash := sha256.Sum256([]byte(device))
	return int(binary.BigEndian.Uint32(hash[:])%100) < r.Percent || slices.Contains(r.Devices, device) || account != "" && slices.Contains(r.Accounts, account)
}

// Item retains the original signed bytes separately from the administrative view.
type Item struct {
	ID           int64  `json:"id"`
	Channel      string `json:"channel"`
	Version      int64  `json:"version"`
	VersionName  string `json:"versionName"`
	PatchVersion int64  `json:"patchVersion"`
	PatchBaseID  string `json:"patchBaseId"`
	PatchMode    string `json:"patchMode"`
	Changelog    string `json:"changelog"`
	Size         int64  `json:"size"`
	SHA256       string `json:"sha256"`
	Status       Status `json:"status"`
	Rollout
	CreatedAt   int64            `json:"createdAt"`
	UpdatedAt   int64            `json:"updatedAt"`
	Cleaned     bool             `json:"cleaned"`
	Events      map[string]int64 `json:"events"`
	Failures    map[string]int64 `json:"failures"`
	LastFailure string           `json:"lastFailure"`
	// Distinct installations since the device reporting migration.
	ReportingDevices int64  `json:"reportingDevices"`
	FailedDevices    int64  `json:"failedDevices"`
	RollbackDevices  int64  `json:"rollbackDevices"`
	Pin              string `json:"-"`
	Config           []byte `json:"-"`
	Withdrawal       []byte `json:"-"`
}

// Distribution counts installations by their latest reported running version.
type Distribution struct {
	Channel      string `json:"channel"`
	Version      int64  `json:"version"`
	PatchVersion int64  `json:"patchVersion"`
	Devices      int64  `json:"devices"`
}

// Dashboard exposes counters, never credentials or bearer tokens.
type Dashboard struct {
	Items        []Item          `json:"items"`
	StorageBytes int64           `json:"storageBytes"`
	TokenActive  bool            `json:"tokenActive"`
	Channels     map[string]bool `json:"channels"`
	Distribution []Distribution  `json:"distribution"`
}

// Event contains only bounded identifiers and allowlisted event data.
type Event struct {
	Channel       string `json:"channel"`
	InstallID     string `json:"installId"`
	Version       int64  `json:"version"`
	PatchVersion  int64  `json:"patchVersion"`
	Event         string `json:"event"`
	Reason        string `json:"reason"`
	TargetVersion int64  `json:"targetVersion"`
	TargetPatch   int64  `json:"targetPatch"`
}

// Failure identifies a report that contributes to the last failure display.
func (e Event) Failure() bool { return strings.HasSuffix(e.Event, "_failed") || e.Event == "rollback" }

// Valid prevents raw exception texts and device details from reaching storage.
func (e Event) Valid() bool {
	if !ValidID(e.InstallID) || e.Channel != "debug" && e.Channel != "release" || e.Version <= 0 || e.PatchVersion < 0 || e.TargetVersion < 0 || e.TargetPatch < 0 {
		return false
	}
	return slices.Contains([]string{"check", "download", "download_failed", "install", "install_failed", "merge", "merge_failed", "load", "load_failed", "rollback"}, e.Event) &&
		slices.Contains([]string{"", "network", "storage", "signature", "merge", "load", "withdrawn", "installer", "permission"}, e.Reason)
}

// Query is built from the public request and optional authenticated account.
type Query struct {
	Channel, Pin, Device, Account, BaseID string
	Version                               int64
	RunningPatch, StagedPatch             int64
	Compact                               bool
}
