package store

import "context"

// Todos uses the authenticated pair transaction. Only shared records enter this capability.
type Todos interface {
	Todos(context.Context, *TodoChange) (TodoBook, bool, error)
}

// TodoStep is a checklist row with its own completion flag.
type TodoStep struct {
	Title string `json:"title"`
	Done  bool   `json:"done"`
}

// Todo excludes local alarms and all assignment authority.
type Todo struct {
	Shopping *Product   `json:"shopping,omitempty"`
	Title    string     `json:"title"`
	Steps    []TodoStep `json:"steps,omitempty"`
	Date     string     `json:"date,omitempty"`
	Time     string     `json:"time,omitempty"`
	Zone     string     `json:"zone,omitempty"`
	Repeat   string     `json:"repeat,omitempty"`
	Anchor   int        `json:"anchor,omitempty"`
	Done     bool       `json:"done"`
}

// TodoChange can carry content only when saving.
type TodoChange struct {
	Checkout *Checkout `json:"checkout,omitempty"`
	Couple   string    `json:"couple"`
	ID       string    `json:"id"`
	Revision int64     `json:"revision"`
	Action   string    `json:"action"`
	Task     *Todo     `json:"task,omitempty"`
}

// TodoItem records who asked, never a client-provided recipient.
type TodoItem struct {
	Order        string   `json:"order,omitempty"`
	Transactions []string `json:"transactions,omitempty"`
	ID           string   `json:"id"`
	Owner        string   `json:"owner"`
	Revision     int64    `json:"revision"`
	Task         Todo     `json:"task"`
	RequestedBy  string   `json:"requestedBy"`
	Assignee     string   `json:"assignee"`
}

// TodoBook is the visible set, with no tombstone contents.
type TodoBook struct {
	Resolved    string     `json:"resolved,omitempty"`
	Committed   bool       `json:"committed,omitempty"`
	Receipt     []string   `json:"receipt,omitempty"`
	Recoverable bool       `json:"recoverable,omitempty"`
	Shopping    bool       `json:"shopping"`
	Posted      Rows       `json:"posted,omitempty"`
	Couple      string     `json:"couple"`
	Items       []TodoItem `json:"items"`
}

// Product describes one independently claimable item. Estimate is the line total in fen.
type Product struct {
	List     string `json:"list"`
	Quantity string `json:"quantity"`
	Unit     string `json:"unit"`
	Estimate int64  `json:"estimate"`
}

// Checkout contains only the confirmed ledger fields and selected cart references.
type Checkout struct {
	Link    string        `json:"link,omitempty"`
	Order   string        `json:"order"`
	Items   []CartItem    `json:"items"`
	Account string        `json:"account"`
	Seconds int64         `json:"seconds"`
	Total   int64         `json:"total"`
	Parts   []ExpensePart `json:"parts"`
}

// CartItem binds a purchase to the exact version reviewed by the assignee.
type CartItem struct {
	ID       string `json:"id"`
	Revision int64  `json:"revision"`
}

// ExpensePart uses integer fen only.
type ExpensePart struct {
	Amount   int64  `json:"amount"`
	Category string `json:"category"`
}
