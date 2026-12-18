package store

// ChatStar omits owner and content. A blank revision creates a new bookmark.
type ChatStar struct {
	Couple   string `json:"couple"`
	Message  string `json:"message"`
	Shared   bool   `json:"shared"`
	Tags     string `json:"tags"`
	Revision string `json:"revision"`
	Remove   bool   `json:"remove"`
}
