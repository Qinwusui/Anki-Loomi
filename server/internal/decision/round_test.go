package decision

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
)

type mockJudge func(context.Context, string, []string, [2]string) ([][2]float64, error)

func (m mockJudge) Evaluate(c context.Context, t string, o []string, n [2]string) ([][2]float64, error) {
	return m(c, t, o, n)
}

// TestFairness keeps text analysis automatic while preserving provider and veto boundaries.
func TestFairness(t *testing.T) {
	for _, tc := range []struct {
		name                         string
		consent                      [2]bool
		fail, disabled, withoutNotes bool
		score, calls                 int
		mode                         string
	}{
		{name: "default", score: 75, calls: 1, mode: "assisted"},
		{name: "legacy consent", consent: [2]bool{true, true}, score: 75, calls: 1, mode: "assisted"},
		{name: "one legacy consent", consent: [2]bool{true, false}, score: 75, calls: 1, mode: "assisted"},
		{name: "offline", fail: true, score: 84, calls: 1, mode: "fallback"},
		{name: "disabled", disabled: true, score: 84, mode: "rules"},
		{name: "without notes", withoutNotes: true, score: 84, mode: "rules"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			calls := 0
			judge := mockJudge(func(_ context.Context, _ string, labels []string, _ [2]string) ([][2]float64, error) {
				calls++
				if len(labels) != 1 || labels[0] != "A" {
					t.Fatal("veto leaked")
				}
				if tc.fail {
					return nil, ErrEvaluation
				}
				return [][2]float64{{25, 100}}, nil
			})
			r := Round{Public: Public{Options: []string{"A", "B"}, Choice: -1}}
			r.Forms = [2]*Vote{{Ratings: []int{2, 3}, Consent: tc.consent[0], Note: "甜"}, {Ratings: []int{3, 0}, Consent: tc.consent[1], Note: "暖"}}
			if tc.withoutNotes {
				r.Forms[0].Note, r.Forms[1].Note = "", ""
			}
			var provider Judge = judge
			if tc.disabled {
				provider = nil
			}
			r.rank(t.Context(), provider)
			if calls != tc.calls || r.Choice != 0 || r.Ranking[0].Score != tc.score || r.Mode != tc.mode {
				t.Fatalf("score %v calls %d mode %s", r.Ranking, calls, r.Mode)
			}
		})
	}
}

type stubTransport func(*http.Request) (*http.Response, error)

func (m stubTransport) RoundTrip(r *http.Request) (*http.Response, error) { return m(r) }
func TestDecisionTransport(t *testing.T) {
	for _, body := range []string{`{"answers":{"rating_0_0":{"type":"score","score":3}}}`, `{"answers":{}}`, `{"answers":{"rating_0_0":{"type":"score","score":5}}}`} {
		client := Gemini{"test", stubTransport(func(r *http.Request) (*http.Response, error) {
			if r.URL.Path != "/v1beta/decisions" || r.Header.Get("x-goog-api-key") != "test" {
				t.Fatal("wrong protocol")
			}
			if err := r.Body.Close(); err != nil {
				t.Fatal(err)
			}
			return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(body))}, nil
		})}
		result, err := client.Evaluate(t.Context(), "颜色", []string{"蓝"}, [2]string{"冷色", ""})
		if strings.Contains(body, ":3") {
			if err != nil || result[0][0] != 75 {
				t.Fatal("invalid mapping")
			}
		} else if !errors.Is(err, ErrEvaluation) {
			t.Fatal("invalid provider answer accepted")
		}
	}
}
