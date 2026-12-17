package life

import (
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	"com.anki.loomi/server/internal/aitask"
)

// TestGenerationDisposition exercises classification before any retry is scheduled.
func TestGenerationDisposition(t *testing.T) {
	for _, tc := range []struct {
		status         int
		body           string
		retry, unknown bool
	}{
		{429, "", true, false}, {503, "", true, false}, {400, "", false, false}, {403, "", false, false}, {504, "", false, true},
		{200, `{"candidates":[]}`, true, false},
		{200, `{"candidates":[{"finishReason":"STOP","content":{"parts":[]}}]}`, true, false},
		{200, `{"promptFeedback":{"blockReason":"SAFETY"}}`, false, false},
		{200, `{"candidates":[{"finishReason":"SAFETY"}]}`, false, false},
		{200, `{"candidates":[`, false, true},
	} {
		resp := &http.Response{StatusCode: tc.status, Body: io.NopCloser(strings.NewReader(tc.body))}
		_, err := readGeneration(resp, Receipt)
		if !errors.Is(err, ErrProvider) || errors.Is(err, aitask.ErrRetry) != tc.retry || errors.Is(err, aitask.ErrUnknown) != tc.unknown {
			t.Fatalf("unexpected classification for %d %q", tc.status, tc.body)
		}
	}
}
