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
	Title  string     `json:"title"`
	Steps  []TodoStep `json:"steps,omitempty"`
	Date   string     `json:"date,omitempty"`
	Time   string     `json:"time,omitempty"`
	Zone   string     `json:"zone,omitempty"`
	Repeat string     `json:"repeat,omitempty"`
	Anchor int        `json:"anchor,omitempty"`
	Done   bool       `json:"done"`
}

// TodoChange can carry content only when saving.
type TodoChange struct {
	Couple   string `json:"couple"`
	ID       string `json:"id"`
	Revision int64  `json:"revision"`
	Action   string `json:"action"`
	Task     *Todo  `json:"task,omitempty"`
}

// TodoItem records who asked, never a client-provided recipient.
type TodoItem struct {
	ID          string `json:"id"`
	Owner       string `json:"owner"`
	Revision    int64  `json:"revision"`
	Task        Todo   `json:"task"`
	RequestedBy string `json:"requestedBy"`
	Assignee    string `json:"assignee"`
}

// TodoBook is the visible set, with no tombstone contents.
type TodoBook struct {
	Couple string     `json:"couple"`
	Items  []TodoItem `json:"items"`
}
