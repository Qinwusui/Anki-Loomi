package insights

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

// transportFunc intercepts external calls without changing the process-wide HTTP transport.
type transportFunc func(*http.Request) (*http.Response, error)

// RoundTrip routes requests to the in-memory provider.
func (f transportFunc) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

// fixture builds the provider payload through the same privacy boundary as a real report.
func fixture(t *testing.T, shared, details bool) Summary {
	t.Helper()
	now := time.Date(2026, 3, 10, 0, 0, 0, 0, time.UTC)
	s, err := Analyze([]Entry{{now, "CNY", "expense", "机密分类", 123, true}}, "2026-03", now, shared, details)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// TestGeminiPayload verifies exact preview parity, endpoint and private-response filtering.
func TestGeminiPayload(t *testing.T) {
	data := []Summary{fixture(t, false, true), fixture(t, true, false)}
	const question = "两份账单中哪项支出最高？"
	g := Gemini{Key: t.Name(), Transport: transportFunc(func(r *http.Request) (*http.Response, error) {
		if r.Method != "POST" || r.URL.String() != "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent" || r.Header.Get("x-goog-api-key") != t.Name() {
			t.Fatal("invalid endpoint or key transport")
		}
		if _, ok := r.Context().Deadline(); !ok {
			t.Fatal("missing deadline")
		}
		raw, err := io.ReadAll(r.Body)
		if err != nil {
			t.Fatal(err)
		}
		if strings.Contains(string(raw), "机密") || strings.Contains(string(raw), t.Name()) {
			t.Fatal("private input in payload")
		}
		var payload struct {
			Contents          []struct{ Parts []struct{ Text string } }
			GenerationConfig  struct{ MaxOutputTokens int }
			SystemInstruction struct{ Parts []struct{ Text string } }
		}
		if err := json.Unmarshal(raw, &payload); err != nil {
			t.Fatal(err)
		}
		if len(payload.Contents) != 1 || len(payload.SystemInstruction.Parts) == 0 || payload.GenerationConfig.MaxOutputTokens <= 0 {
			t.Fatal("missing request controls")
		}
		var input string
		for _, p := range payload.Contents[0].Parts {
			input += p.Text
		}
		if !strings.Contains(input, data[0].Preview()) || !strings.Contains(input, data[1].Preview()) || !strings.Contains(input, question) {
			t.Fatal("missing preview or question")
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"candidates":[{"finishReason":"STOP","content":{"parts":[{"thought":true,"text":"private"},{"text":"建议"},{"text":"少花"}]}}]}`))}, nil
	})}
	text, err := g.Generate(t.Context(), data, question)
	if err != nil || text != "建议少花" {
		t.Errorf("got %q %v", text, err)
	}
}

// TestGeminiFailure rejects unsafe replies, redirects and oversized or incomplete responses.
func TestGeminiFailure(t *testing.T) {
	data := []Summary{fixture(t, false, true)}
	for _, tc := range []struct {
		status int
		body   string
	}{
		{307, "private"}, {400, "private"}, {200, "invalid private"},
		{200, `{"candidates":[]}`},
		{200, `{"candidates":[{"finishReason":"SAFETY","content":{"parts":[{"text":"private"}]}}]}`},
		{200, `{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":" ` + strings.Repeat("a", 300000) + `"}]}}]}`},
		{200, `{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":" ` + strings.Repeat("a", 20000) + `"}]}}]}`},
	} {
		calls := 0
		g := Gemini{Key: t.Name(), Transport: transportFunc(func(r *http.Request) (*http.Response, error) {
			calls++
			if calls > 1 {
				t.Fatal("followed redirect")
			}
			return &http.Response{StatusCode: tc.status, Header: http.Header{"Location": []string{"https://example.invalid"}}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		text, err := g.Generate(t.Context(), data, "")
		if calls != 1 || !errors.Is(err, ErrProvider) || strings.Contains(err.Error(), "private") || text != "" {
			t.Fatalf("unexpected response status %d", tc.status)
		}
	}
}

// TestGeminiGuards refuses invalid and canceled requests before sending any data.
func TestGeminiGuards(t *testing.T) {
	g := Gemini{Key: t.Name(), Transport: transportFunc(func(*http.Request) (*http.Response, error) { t.Fatal("unexpected provider call"); return nil, nil })}
	s := fixture(t, false, false)
	for _, tc := range []struct {
		data []Summary
		q    string
	}{
		{nil, ""}, {[]Summary{s}, strings.Repeat("问", 4301)}, {[]Summary{s, s}, ""}, {[]Summary{s, s, s}, "追问"},
	} {
		if _, err := g.Generate(t.Context(), tc.data, tc.q); !errors.Is(err, ErrProvider) {
			t.Errorf("got %v", err)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := g.Generate(ctx, []Summary{s}, ""); !errors.Is(err, context.Canceled) {
		t.Errorf("got %v", err)
	}
}

// TestGeminiCancellation verifies transport failures cannot hide a canceled parent.
func TestGeminiCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	g := Gemini{Key: t.Name(), Transport: transportFunc(func(r *http.Request) (*http.Response, error) {
		cancel()
		return nil, r.Context().Err()
	})}
	if _, err := g.Generate(ctx, []Summary{fixture(t, false, false)}, ""); !errors.Is(err, context.Canceled) {
		t.Errorf("got %v", err)
	}
}
