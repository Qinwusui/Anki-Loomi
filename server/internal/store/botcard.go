package store

// BotCard is a server-authored snapshot. References carry identifiers only and require a live lookup.
type BotCard struct {
	Bot        string   `json:"bot"`
	Kind       string   `json:"kind"`
	Title      string   `json:"title"`
	Body       string   `json:"body,omitempty"`
	Selected   string   `json:"selected,omitempty"`
	Unselected []string `json:"unselected,omitempty"`
	Pending    bool     `json:"pending,omitempty"`
	Source     string   `json:"source,omitempty"`
	SourceID   string   `json:"source_id,omitempty"`
}
