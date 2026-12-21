// Package life defines the typed, preview-first contract for the couple's AI tools.
package life

import (
	"context"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/aitask"
)

// Feature names double as the persistent policy keys.
type Feature string

const (
	Review   Feature = "review"
	Receipt  Feature = "receipt"
	Date     Feature = "date"
	Daily    Feature = "daily"
	Reflect  Feature = "reflect"
	Memoir   Feature = "memoir"
	Chat     Feature = "chat"
	Surprise Feature = "surprise"
	Wish     Feature = "wish"
)

// Item represents one editable suggestion. Money is integer minor units.
type Item struct {
	Title    string `json:"title"`
	Body     string `json:"body"`
	Category string `json:"category"`
	Kind     string `json:"kind"`
	Date     string `json:"date"`
	Currency string `json:"currency"`
	Cents    int64  `json:"cents"`
}

// Output carries only displayable content and aggregate billing counters.
type Output struct {
	Title        string `json:"title"`
	Body         string `json:"body"`
	Items        []Item `json:"items"`
	InputTokens  int    `json:"-"`
	OutputTokens int    `json:"-"`
}

// Redact filters only display strings, preserving the validated numeric and enum fields.
func (o *Output) Redact() bool {
	clean := func(s *string) bool {
		if *s == "" {
			return true
		}
		*s = aisafe.Text(*s)
		return *s != ""
	}
	if !clean(&o.Title) || !clean(&o.Body) {
		return false
	}
	for i := range o.Items {
		x := &o.Items[i]
		if !clean(&x.Title) || !clean(&x.Body) || !clean(&x.Category) {
			return false
		}
	}
	return true
}

// Generator receives the reviewed text and optional authorized JPEGs.
type Generator interface {
	Generate(context.Context, Feature, string, []string) (Output, error)
}

// PhotoLoader resolves an authorized album asset to a resized JPEG.
type PhotoLoader func(context.Context, string) (string, error)

// OnDay restricts a memoir to prior years of one Beijing calendar date and couple.
type OnDay struct {
	// Cancellation must use the mode of the original signed preview.
	Testing bool   `json:"testing,omitempty"`
	Date    string `json:"date"`
	Pair    string `json:"pair"`
}

// Request supplies a draft operation or a one-use generation consent.
type Request struct {
	OnDay        *OnDay   `json:"on_day,omitempty"`
	Session      string   `json:"-"` // From the authenticated HTTP claims only.
	RequestID    string   `json:"request_id,omitempty"`
	Action       string   `json:"action"`
	Feature      Feature  `json:"feature"`
	Period       string   `json:"period"`
	Text         string   `json:"text"`
	Style        string   `json:"style"`
	IDs          []string `json:"ids"`
	Images       []string `json:"images"`
	AlbumImages  []string `json:"album_images"`
	Token        string   `json:"token"`
	ID           string   `json:"id"`
	Agree        bool     `json:"agree"`
	GoalCents    int64    `json:"goal_cents"`
	SavedCents   int64    `json:"saved_cents"`
	MonthlyCents int64    `json:"monthly_cents"`
	Note         string   `json:"note"`
}

// Draft is private until explicitly shared with the current partner.
type Draft struct {
	Output
	ID           string   `json:"id"`
	Feature      Feature  `json:"feature"`
	Period       string   `json:"period"`
	CreatedAt    int64    `json:"created_at"`
	Photos       []string `json:"photos"`
	Shared       bool     `json:"shared"`
	Owner        bool     `json:"owner"`
	Favorite     bool     `json:"favorite"`
	Posted       bool     `json:"posted"`
	GoalCents    int64    `json:"goal_cents"`
	SavedCents   int64    `json:"saved_cents"`
	MonthlyCents int64    `json:"monthly_cents"`
	Note         string   `json:"note"`
}

// Source labels are for local selection, never authoritative provider input.
type Source struct {
	At    int64  `json:"at,omitempty"`
	ID    string `json:"id"`
	Kind  string `json:"kind"`
	Label string `json:"label"`
}

// FeatureState projects the effective per-user or per-pair policy.
type FeatureState struct {
	Feature Feature `json:"feature"`
	Label   string  `json:"label"`
	Enabled bool    `json:"enabled"`
}

// State never contains the other member's private drafts or future questions.
type State struct {
	// Rejected fences a rolled-back confirmation or a request cancelled before admission.
	Rejected  bool           `json:"rejected,omitempty"`
	OnDay     *OnDay         `json:"on_day,omitempty"`
	RequestID string         `json:"request_id,omitempty"`
	Tasks     []aitask.Task  `json:"tasks,omitempty"`
	Enabled   bool           `json:"enabled"`
	Testing   bool           `json:"testing"`
	AutoChat  bool           `json:"auto_chat"`
	Features  []FeatureState `json:"features"`
	Preview   string         `json:"preview,omitempty"`
	Token     string         `json:"token,omitempty"`
	Message   string         `json:"message,omitempty"`
	Drafts    []Draft        `json:"drafts"`
	Sources   []Source       `json:"sources"`
}

// Policy is the administrator-editable part of a usage rule.
type Policy struct {
	Feature Feature `json:"feature"`
	Enabled bool    `json:"enabled"`
}

// Usage is aggregated without any user content.
type Usage struct {
	FeatureState
	Used         int `json:"used"`
	InputTokens  int `json:"input_tokens"`
	OutputTokens int `json:"output_tokens"`
}

// Settings returns effective access and current Beijing week usage.
type Settings struct {
	Enabled  bool    `json:"enabled"`
	Features []Usage `json:"features"`
}
