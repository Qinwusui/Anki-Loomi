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

func TestFairness(t *testing.T) {
	for _, tc := range []struct {
		name          string
		consent, fail bool
		score, calls  int
	}{
		{"without consent", false, false, 84, 0},
		{"both consent", true, false, 75, 1},
		{"offline", true, true, 84, 1},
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
			r.Forms = [2]*Vote{{Ratings: []int{2, 3}, Consent: true, Note: "甜"}, {Ratings: []int{3, 0}, Consent: tc.consent, Note: "暖"}}
			r.rank(t.Context(), judge)
			if calls != tc.calls || r.Choice != 0 || r.Ranking[0].Score != tc.score {
				t.Fatalf("score %v calls %d", r.Ranking, calls)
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
