// Package decision owns the two-person decision state machine. No raw form crosses the pair boundary.
package decision

import (
	"context"
	"math"
	"slices"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/store"
)

// Vote is private and is only projected back to its author.
type Vote struct {
	Ratings  []int  `json:"ratings"`
	Flexible bool   `json:"flexible"`
	Note     string `json:"note"`
	// Consent is retained for older clients; provider availability controls evaluation.
	Consent bool `json:"consent"`
}

// Request names exactly one revision, including the round being replaced.
type Request struct {
	Couple  string   `json:"couple"`
	ID      string   `json:"id"`
	Version int      `json:"version"`
	Action  string   `json:"action"`
	Title   string   `json:"title"`
	Options []string `json:"options"`
	Vote    Vote     `json:"vote"`
	Index   int      `json:"index"`
}
type Item struct {
	Index int `json:"index"`
	Score int `json:"score"`
}
type Public struct {
	ID       string   `json:"id"`
	Version  int      `json:"version"`
	Title    string   `json:"title"`
	Options  []string `json:"options"`
	Invite   string   `json:"invite"`
	Ranking  []Item   `json:"ranking"`
	Choice   int      `json:"choice"`
	Done     bool     `json:"done"`
	Reminded bool     `json:"reminded"`
	Shared   bool     `json:"shared"`
	Mode     string   `json:"mode"`
	Created  int64    `json:"created"`
}

// Round is serialized only into the encrypted SQLite payload.
type Round struct {
	Public
	Forms [2]*Vote
	OK    [2]bool
}
type View struct {
	Public
	Mine             *Vote `json:"mine,omitempty"`
	OtherSubmitted   bool  `json:"other_submitted"`
	Confirmed        bool  `json:"confirmed"`
	PartnerConfirmed bool  `json:"partner_confirmed"`
}
type Result struct {
	Current   *View    `json:"current,omitempty"`
	History   []Public `json:"history"`
	Available bool     `json:"available"`
}

func (r Round) For(side int) View {
	return View{r.Public, r.Forms[side], r.Forms[1-side] != nil, r.OK[side], r.OK[1-side]}
}

// Judge receives no identity, coordinates, history, explicit votes or excluded options.
type Judge interface {
	Evaluate(context.Context, string, []string, [2]string) ([][2]float64, error)
}

func (r *Round) valid(index int) bool {
	return slices.ContainsFunc(r.Ranking, func(x Item) bool { return x.Index == index })
}
func newRound(q Request, id string, now int64) (Round, error) {
	title := strings.TrimSpace(q.Title)
	if title == "" || utf8.RuneCountInString(title) > 48 || len(q.Options) < 2 || len(q.Options) > 8 {
		return Round{}, store.Bad
	}
	seen := map[string]bool{}
	for i, v := range q.Options {
		v = strings.TrimSpace(v)
		if v == "" || seen[v] || utf8.RuneCountInString(v) > 24 {
			return Round{}, store.Bad
		}
		seen[v] = true
		q.Options[i] = v
	}
	return Round{Public: Public{ID: id, Title: title, Options: q.Options, Created: now, Choice: -1}}, nil
}

// Apply checks both revision and round so stale clients cannot confirm another choice.
func (r *Round) Apply(ctx context.Context, side int, q Request, id string, now int64, judge Judge) (string, error) {
	if q.ID != r.ID || q.Version != r.Version {
		return "", store.Conflict
	}
	if q.Action == "create" {
		next, e := newRound(q, id, now)
		if e != nil {
			return "", e
		}
		*r = next
		r.Version = 1
		return "邀请你一起决定 · " + r.Title, nil
	}
	if r.ID == "" || r.Done && q.Action != "share" {
		return "", store.Conflict
	}
	var text string
	switch q.Action {
	case "submit":
		v := q.Vote
		if r.Forms[side] != nil {
			return "", store.Conflict
		}
		if len(v.Ratings) != len(r.Options) || utf8.RuneCountInString(v.Note) > 180 {
			return "", store.Bad
		}
		for _, k := range v.Ratings {
			if k < 0 || k > 3 {
				return "", store.Bad
			}
		}
		v.Note = strings.TrimSpace(v.Note)
		if v.Flexible {
			v.Note = ""
		}
		r.Forms[side] = &v
		if r.Forms[1-side] != nil {
			r.rank(ctx, judge)
		}
	case "revise":
		if r.Forms[side] == nil {
			return "", store.Conflict
		}
		r.Forms[side] = nil
		r.OK = [2]bool{}
		r.Ranking = nil
		r.Choice = -1
		r.Mode = ""
		r.Reminded = false
		// Keep resetting the legacy client flag while retaining the other person's vote.
		if p := r.Forms[1-side]; p != nil {
			p.Consent = false
		}
	case "choose":
		if !r.valid(q.Index) || q.Index == r.Choice {
			return "", store.Bad
		}
		r.Choice = q.Index
		r.OK = [2]bool{}
	case "confirm", "undo":
		if !r.valid(r.Choice) || q.Index != r.Choice || r.OK[side] == (q.Action == "confirm") {
			return "", store.Conflict
		}
		r.OK[side] = q.Action == "confirm"
		r.Done = r.OK[0] && r.OK[1]
		if r.Done {
			r.Forms = [2]*Vote{}
		}
	case "remind":
		if r.Forms[side] == nil || r.Forms[1-side] != nil || r.Reminded {
			return "", store.Conflict
		}
		r.Reminded = true
		text = "等你一起决定 · " + r.Title
	case "share":
		if !r.Done || r.Shared {
			return "", store.Conflict
		}
		r.Shared = true
		text = "我们决定好啦 · " + r.Title + "  " + r.Options[r.Choice]
	default:
		return "", store.Bad
	}
	r.Version++
	return text, nil
}

// rank excludes vetoes and automatically evaluates notes when a provider is configured.
// Invalid or unavailable AI falls back to the explicit ratings.
func (r *Round) rank(ctx context.Context, judge Judge) {
	r.Mode = "rules"
	labels := []string{}
	for i, label := range r.Options {
		if r.Forms[0].Ratings[i] == 0 || r.Forms[1].Ratings[i] == 0 {
			continue
		}
		r.Ranking = append(r.Ranking, Item{Index: i, Score: -1})
		labels = append(labels, label)
	}
	if len(labels) == 0 {
		return
	}
	notes := [2]string{r.Forms[0].Note, r.Forms[1].Note}
	var ai [][2]float64
	if judge != nil && notes != [2]string{} {
		r.Mode = "fallback"
		values, e := judge.Evaluate(ctx, r.Title, labels, notes)
		if e == nil && len(values) == len(labels) {
			ai = values
			r.Mode = "assisted"
		}
	}
	for k, item := range r.Ranking {
		var scores []float64
		for side, v := range r.Forms {
			if v.Flexible {
				continue
			}
			value := [4]float64{0, 55, 80, 100}[v.Ratings[item.Index]]
			if ai != nil && v.Note != "" {
				value = .8*value + .2*ai[k][side]
			}
			scores = append(scores, value)
		}
		switch len(scores) {
		case 1:
			r.Ranking[k].Score = int(math.Round(scores[0]))
		case 2:
			r.Ranking[k].Score = int(math.Round(.6*min(scores[0], scores[1]) + .2*(scores[0]+scores[1])))
		}
	}
	slices.SortStableFunc(r.Ranking, func(a, b Item) int { return b.Score - a.Score })
	r.Choice = r.Ranking[0].Index
}
