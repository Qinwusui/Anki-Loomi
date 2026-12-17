package store

// ChatLink identifies an active couple's shared record. Only identifiers and a user
// caption enter the chat history. Title, details and media require a fresh lookup.
type ChatLink struct {
	Couple  string `json:"couple"`
	Source  string `json:"source"`
	ID      string `json:"id"`
	Request string `json:"request"`
	Caption string `json:"caption"`
	Offset  int64  `json:"-"`
}
