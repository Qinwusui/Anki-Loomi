package store

// JarItem is a single-currency goal or a reference to an existing transfer. No assistant payload crosses this boundary.
type JarItem struct {
	Currency string `json:"currency,omitempty"`
	ID       string `json:"id"`
	User     string `json:"user"`
	Kind     string `json:"kind"`
	Jar      string `json:"jar,omitempty"`
	Name     string `json:"name,omitempty"`
	Amount   int64  `json:"amount,omitempty"`
	Monthly  int64  `json:"monthly,omitempty"`
	Wish     string `json:"wish,omitempty"`
	Goal     string `json:"goal,omitempty"`
	Transfer string `json:"transfer,omitempty"`
}

// JarPatch is applied atomically at the pair revision seen in the preview.
type JarPatch struct {
	Couple   string    `json:"couple"`
	Revision int       `json:"revision"`
	Items    []JarItem `json:"items"`
}

// JarBook retains only operation IDs after unlinking, for recovery after a lost reply.
type JarBook struct {
	Couple  string    `json:"couple"`
	History []string  `json:"history"`
	Items   []JarItem `json:"items"`
}
