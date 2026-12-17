package store

// BotProfile is one current, owner-correctable observation. Evidence never leaves storage.
type BotProfile struct {
	ID        string `json:"id"`
	Owner     string `json:"owner"`
	Text      string `json:"text"`
	UpdatedAt int64  `json:"updated_at"`
}

// BotReport contains the exact public weekly snapshot, including statistical fallback.
type BotReport struct {
	ID        string `json:"id"`
	Title     string `json:"title"`
	Body      string `json:"body"`
	CreatedAt int64  `json:"created_at"`
}
