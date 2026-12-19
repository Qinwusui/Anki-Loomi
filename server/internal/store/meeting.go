package store

// MeetingPlace is an explicit shared proposal, independent of personal safety fences.
type MeetingPlace struct {
	Name      string   `json:"name"`
	Latitude  *float64 `json:"latitude"`
	Longitude *float64 `json:"longitude"`
	Radius    int      `json:"radius"`
}

// MeetingRequest binds a command to the exact account, pair and previewed generation.
type MeetingRequest struct {
	Round    string        `json:"round,omitempty"`
	CoupleID string        `json:"couple_id"`
	UserID   string        `json:"user_id"`
	Version  string        `json:"version"`
	Action   string        `json:"action"`
	Place    *MeetingPlace `json:"place,omitempty"`
}

// DistanceSample never includes either endpoint, city, direction or device identifier.
type DistanceSample struct {
	At     int64 `json:"at"`
	Meters int   `json:"meters"`
}

// MeetingState reports consent from the authenticated viewer's perspective.
type MeetingState struct {
	Round     string           `json:"round,omitempty"`
	CoupleID  string           `json:"couple_id"`
	UserID    string           `json:"user_id"`
	Version   string           `json:"version"`
	Place     *MeetingPlace    `json:"place,omitempty"`
	Mine      bool             `json:"mine"`
	Confirmed bool             `json:"confirmed"`
	TrendMine bool             `json:"trend_mine"`
	TrendPeer bool             `json:"trend_peer"`
	Trend     bool             `json:"trend"`
	Samples   []DistanceSample `json:"samples,omitempty"`
}
