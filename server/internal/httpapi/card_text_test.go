package httpapi

import (
	"io"
	"net/http"
	"strings"
	"testing"
)

type botTestTransport func(*http.Request) (*http.Response, error)

func (f botTestTransport) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

// TestBotTextBoundary uses a local transport. The request contains no unredacted phone or health line.
func TestBotTextBoundary(t *testing.T) {
	calls := 0
	transport := botTestTransport(func(req *http.Request) (*http.Response, error) {
		calls++
		data, err := io.ReadAll(req.Body)
		check(t, err)
		check(t, req.Body.Close())
		if strings.Contains(string(data), "13812345678") || strings.Contains(string(data), "经期") || !strings.Contains(string(data), "散步") {
			t.Fatal("unexpected outbound data")
		}
		const response = `{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"hidden","thought":true},{"text":"一起散步。\n手机号13812345678"}]}}]}`
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(response))}, nil
	})
	answer, err := generateBotText(t.Context(), "test", "散步\n经期记录\n电话13812345678", nil, transport)
	check(t, err)
	if !strings.Contains(answer, "一起散步") || strings.Contains(answer, "hidden") || strings.Contains(answer, "13812345678") {
		t.Fatal("unexpected reply")
	}
	if _, err = generateBotText(t.Context(), "test", "密码", nil, transport); err == nil || calls != 1 {
		t.Fatal("unsafe prompt reached model")
	}
}
