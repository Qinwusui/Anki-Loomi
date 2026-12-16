package life

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"strings"
	"testing"
)

// lifeTransport exercises the actual HTTP client without credentials or network traffic.
type lifeTransport func(*http.Request) (*http.Response, error)

// RoundTrip intercepts the final outbound request, including context and credentials.
func (f lifeTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// modelReply builds an isolated fixture including a private thought and billable usage.
func modelReply(t *testing.T, text string) *http.Response {
	t.Helper()
	quoted, err := json.Marshal(text)
	if err != nil {
		t.Fatal(err)
	}
	body := fmt.Sprintf(`{"usageMetadata":{"promptTokenCount":21,"candidatesTokenCount":8,"thoughtsTokenCount":2},"candidates":[{"finishReason":"STOP","content":{"parts":[{"thought":true,"text":"内部推理"},{"text":%s}]}}]}`, quoted)
	return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(body))}
}

// receiptPhoto generates a JPEG from scratch so no real receipt leaves the process.
func receiptPhoto(t *testing.T) string {
	t.Helper()
	var b bytes.Buffer
	if err := jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, 2, 2)), nil); err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(b.Bytes())
}

const receiptJSON = `{"title":"购物","body":"请核对","items":[{"title":"书店","body":"书","category":"学习","kind":"expense","date":"2026-12-15","currency":"CNY","cents":1280}]}`

// TestGeminiReceipt checks preview parity, multimodal input, response schema and usage.
func TestGeminiReceipt(t *testing.T) {
	photo := receiptPhoto(t)
	const preview = "已确认的明细"
	g := Gemini{Key: t.Name(), Transport: lifeTransport(func(r *http.Request) (*http.Response, error) {
		if r.Method != http.MethodPost || r.URL.String() != "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent" || r.Header.Get("x-goog-api-key") != t.Name() {
			t.Fatal("invalid endpoint or credential transport")
		}
		if _, ok := r.Context().Deadline(); !ok {
			t.Fatal("unbounded request")
		}
		var body struct {
			SystemInstruction struct{ Parts []struct{ Text string } }
			Contents          []struct {
				Role  string
				Parts []struct {
					Text       string
					InlineData struct{ MimeType, Data string }
				}
			}
			GenerationConfig struct {
				ResponseMimeType   string
				MaxOutputTokens    int
				ResponseJsonSchema struct {
					Properties struct {
						Items struct{ Items struct{ Required []string } }
					}
				}
			}
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		if len(body.Contents) != 1 || body.Contents[0].Role != "user" || len(body.Contents[0].Parts) != 2 {
			t.Fatal("incorrect number of user parts")
		}
		parts := body.Contents[0].Parts
		if parts[0].Text != preview || parts[1].InlineData.MimeType != "image/jpeg" || parts[1].InlineData.Data != photo {
			t.Fatal("unreviewed or missing input")
		}
		if len(body.SystemInstruction.Parts) != 1 || strings.Contains(body.SystemInstruction.Parts[0].Text, preview) {
			t.Fatal("untrusted system instruction")
		}
		cfg := body.GenerationConfig
		if cfg.ResponseMimeType != "application/json" || cfg.MaxOutputTokens <= 0 || len(cfg.ResponseJsonSchema.Properties.Items.Items.Required) < 6 {
			t.Fatal("receipt format not constrained")
		}
		return modelReply(t, receiptJSON), nil
	})}
	out, err := g.Generate(t.Context(), Receipt, preview, []string{photo})
	if err != nil || out.Title != "购物" || len(out.Items) != 1 || out.Items[0].Cents != 1280 || out.InputTokens != 21 || out.OutputTokens != 10 {
		t.Fatalf("invalid receipt or token counts: %v", err)
	}
}

// TestGeminiRefusesUnsafeResponses verifies that redirects and private fragments never escape.
func TestGeminiRefusesUnsafeResponses(t *testing.T) {
	for _, tc := range []struct {
		status int
		body   string
	}{
		{307, "private"}, {403, "private"}, {200, "private"}, {200, `{"candidates":[]}`},
		{200, `{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"private"}]}}]}`},
		{200, `{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"private"}]}}]}`},
		{200, strings.Repeat(" ", 512<<10)},
	} {
		calls := 0
		g := Gemini{Key: t.Name(), Transport: lifeTransport(func(*http.Request) (*http.Response, error) {
			calls++
			return &http.Response{StatusCode: tc.status, Header: http.Header{"Location": {"https://example.invalid/"}}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		out, err := g.Generate(t.Context(), Review, "本周", nil)
		if calls != 1 || !errors.Is(err, ErrProvider) || strings.Contains(err.Error(), "private") || out.Body != "" || len(out.Items) > 0 {
			t.Fatalf("unsafe response or redirect: status %d", tc.status)
		}
	}
}

// TestGeminiCanceled stops both before dispatch and during a provider request.
func TestGeminiCanceled(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	calls := 0
	g := Gemini{Key: t.Name(), Transport: lifeTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		cancel()
		return nil, r.Context().Err()
	})}
	for range 2 {
		if _, err := g.Generate(ctx, Review, "本周", nil); !errors.Is(err, context.Canceled) {
			t.Fatalf("lost cancellation: %v", err)
		}
	}
	if calls != 1 {
		t.Fatal("dispatched a canceled request")
	}
}

// TestGeminiInputBounds keeps invalid and unsupported images away from Google.
func TestGeminiInputBounds(t *testing.T) {
	photo := receiptPhoto(t)
	g := Gemini{Key: t.Name(), Transport: lifeTransport(func(*http.Request) (*http.Response, error) {
		t.Fatal("invalid request reached transport")
		return nil, nil
	})}
	for _, tc := range []struct {
		feature Feature
		preview string
		photos  []string
	}{
		{"unknown", "无", nil}, {Review, " ", nil}, {Review, strings.Repeat("字", 12001), nil},
		{Review, "本周", []string{photo}}, {Receipt, "账单", []string{"not a jpeg"}},
		{Memoir, "照片", []string{photo, photo, photo, photo, photo}},
		{Receipt, "账单", []string{strings.Repeat("a", 6<<20)}},
		{Memoir, "照片", []string{base64.StdEncoding.EncodeToString([]byte("not JPEG"))}},
	} {
		if _, err := g.Generate(t.Context(), tc.feature, tc.preview, tc.photos); !errors.Is(err, ErrProvider) {
			t.Error("invalid input accepted")
		}
	}
}

// TestGeminiFeatures checks the persisted shape for every feature, including daily spoilers.
func TestGeminiFeatures(t *testing.T) {
	const summary = `{"title":"建议","body":"一起去公园"}`
	const chapters = `{"title":"故事","body":"简介","items":[{"title":"初见","body":"第一章"},{"title":"后来","body":"第二章"}]}`
	const wish = `{"title":"旅行","body":"分两步","items":[{"title":"旅行","body":"预算","cents":5500},{"title":"买票","body":"选座"}]}`
	const date = `{"title":"约会","body":"备选","items":[{"title":"看海","body":"坐车","cents":520},{"title":"看山","body":"步行","cents":0},{"title":"看电影","body":"影院","cents":1200}]}`
	questions := make([]string, 30)
	for i := range questions {
		questions[i] = fmt.Sprintf(`{"title":"第%d个问题？"}`, i+1)
	}
	daily := `{"title":"泄露后续问题","body":"泄露内容","items":[` + strings.Join(questions, ",") + `]}`
	for _, tc := range []struct {
		feature Feature
		value   string
		count   int
	}{
		{Review, summary, 0}, {Receipt, receiptJSON, 1}, {Date, date, 3}, {Memoir, chapters, 2}, {Daily, daily, 30},
		{Chat, summary, 0}, {Surprise, chapters, 2}, {Wish, wish, 2}, {Reflect, summary, 0},
	} {
		t.Run(string(tc.feature), func(t *testing.T) {
			g := Gemini{Key: t.Name(), Transport: lifeTransport(func(*http.Request) (*http.Response, error) { return modelReply(t, tc.value), nil })}
			out, err := g.Generate(t.Context(), tc.feature, "已确认", nil)
			if err != nil || out.Items == nil || len(out.Items) != tc.count || out.Title == "" {
				t.Fatalf("invalid %s output: %v", tc.feature, err)
			}
			if tc.feature == Daily && (out.Body != "" || strings.Contains(out.Title, "泄露") || out.Items[29].Title != "第30个问题？") {
				t.Fatal("daily question leaked or lost")
			}
		})
	}
}

// TestGeminiBadItems rejects unsafe drafts before any Android action sees them.
func TestGeminiBadItems(t *testing.T) {
	for _, tc := range []struct {
		feature Feature
		value   string
	}{
		{Receipt, strings.Replace(receiptJSON, "1280", "0", 1)},
		{Receipt, strings.Replace(receiptJSON, "1280", "1000000000001", 1)},
		{Receipt, strings.Replace(receiptJSON, "expense", "transfer", 1)},
		{Receipt, strings.Replace(receiptJSON, "CNY", "cny", 1)},
		{Receipt, strings.Replace(receiptJSON, "12-15", "02-30", 1)},
		{Receipt, strings.Replace(receiptJSON, "学习", " ", 1)},
		{Daily, `{"title":"每日一问","body":"","items":[` + strings.Repeat(`{"title":"同一问题？"},`, 29) + `{"title":"同一问题？"}]}`},
		{Wish, receiptJSON}, {Date, receiptJSON}, {Daily, receiptJSON},
		{Chat, `{"title":"空白","body":"  "}`},
		{Review, `{"title":"额外","body":"说明","input_tokens":999}`},
		{Review, `{"title":"多余","body":"数据"}{}`},
	} {
		g := Gemini{Key: t.Name(), Transport: lifeTransport(func(*http.Request) (*http.Response, error) { return modelReply(t, tc.value), nil })}
		if _, err := g.Generate(t.Context(), tc.feature, "已确认", nil); !errors.Is(err, ErrProvider) {
			t.Errorf("invalid %s draft accepted", tc.feature)
		}
	}
}
