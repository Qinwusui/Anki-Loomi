package store

import "context"

// Calendar is a capability scoped to a transaction and its authenticated pair.
type Calendar interface {
	Calendar(context.Context, *CalendarChange) (CalendarBook, bool, error)
}

// DayChange identifies an occurrence before rescheduling. Empty dates cancel it.
type DayChange struct {
	Anchor string `json:"anchor"`
	Date   string `json:"date"`
	Start  string `json:"start"`
	End    string `json:"end"`
}

// Plan deliberately excludes personal reminders and any health data.
type Plan struct {
	Title    string      `json:"title"`
	Date     string      `json:"date"`
	Start    string      `json:"start"`
	End      string      `json:"end"`
	Zone     string      `json:"zone"`
	Kind     string      `json:"kind"`
	Rhythm   string      `json:"rhythm"`
	Rotation string      `json:"rotation"`
	Changes  []DayChange `json:"changes,omitempty"`
}

// CalendarChange checks the previewed version. Only Save and initial Invite carry content.
type CalendarChange struct {
	Couple   string `json:"couple"`
	ID       string `json:"id"`
	Revision int64  `json:"revision"`
	Action   string `json:"action"`
	Plan     *Plan  `json:"plan,omitempty"`
}

// CalendarItem ownership is derived from the session.
type CalendarItem struct {
	ID       string `json:"id"`
	Owner    string `json:"owner"`
	Revision int64  `json:"revision"`
	Status   string `json:"status"`
	Plan     Plan   `json:"plan"`
}

// CalendarBook filters private rows, including rejected and withdrawn invitations.
type CalendarBook struct {
	Couple string         `json:"couple"`
	Items  []CalendarItem `json:"items"`
}
