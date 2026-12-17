package life

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/aitask"
)

// ErrProvider deliberately excludes transport errors, model messages and private previews.
var ErrProvider = errors.New("life assistant unavailable")

// Gemini sends one bounded generateContent request per authorized generation.
type Gemini struct {
	Key       string            // Server-side credential, sent in a header only.
	Transport http.RoundTripper // Optional HTTP transport for integration tests.
}

const lifeEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent"

// inlinePhoto contains the JPEG the user approved, without a URL or a file name.
type inlinePhoto struct {
	MimeType string `json:"mimeType"`
	Data     string `json:"data"`
}

// generationPart represents either one text segment or an inline photo.
type generationPart struct {
	Text       string       `json:"text,omitempty"`
	InlineData *inlinePhoto `json:"inlineData,omitempty"`
}

// generationContent separates trusted instructions from user-provided text and photos.
type generationContent struct {
	Role  string           `json:"role,omitempty"`
	Parts []generationPart `json:"parts"`
}

// generationRequest constrains the provider to a single JSON document.
type generationRequest struct {
	SystemInstruction generationContent   `json:"systemInstruction"`
	Contents          []generationContent `json:"contents"`
	GenerationConfig  struct {
		MaxOutputTokens    int        `json:"maxOutputTokens"`
		ResponseMimeType   string     `json:"responseMimeType"`
		ResponseJSONSchema jsonSchema `json:"responseJsonSchema"`
	} `json:"generationConfig"`
}

// approvedPhotos bounds allocations before decoding untrusted base64 and JPEG headers.
func approvedPhotos(feature Feature, images []string) bool {
	if len(images) > 4 || len(images) > 0 && feature != Receipt && feature != Memoir {
		return false
	}
	remaining := 4 << 20
	for _, image := range images {
		if len(image) > base64.StdEncoding.EncodedLen(remaining) {
			return false
		}
		raw, err := base64.StdEncoding.Strict().DecodeString(image)
		if err != nil || len(raw) > remaining {
			return false
		}
		cfg, err := jpeg.DecodeConfig(bytes.NewReader(raw))
		if err != nil || cfg.Width < 1 || cfg.Height < 1 || int64(cfg.Width)*int64(cfg.Height) > 24_000_000 {
			return false
		}
		remaining -= len(raw)
	}
	return true
}

// generationBody sends exactly the approved text and images and no account metadata.
func generationBody(feature Feature, preview string, images []string) ([]byte, error) {
	spec, ok := formats[feature]
	if !ok || !utf8.ValidString(preview) || utf8.RuneCountInString(preview) > 12000 || strings.TrimSpace(preview) == "" || !approvedPhotos(feature, images) {
		return nil, ErrProvider
	}
	user := generationContent{Role: "user", Parts: []generationPart{{Text: preview}}}
	for _, image := range images {
		user.Parts = append(user.Parts, generationPart{InlineData: &inlinePhoto{MimeType: "image/jpeg", Data: image}})
	}
	payload := generationRequest{SystemInstruction: generationContent{Parts: []generationPart{{Text: instructions + spec.prompt}}}, Contents: []generationContent{user}}
	payload.GenerationConfig.MaxOutputTokens = 8192
	payload.GenerationConfig.ResponseMimeType = "application/json"
	payload.GenerationConfig.ResponseJSONSchema = spec.schema(feature)
	raw, err := json.Marshal(payload)
	if err != nil {
		return nil, ErrProvider
	}
	return raw, nil
}

// Generate propagates cancellation to the actual network request and refuses redirects.
func (g Gemini) Generate(ctx context.Context, feature Feature, preview string, images []string) (Output, error) {
	if err := ctx.Err(); err != nil {
		return Output{}, err
	}
	if strings.TrimSpace(g.Key) == "" {
		return Output{}, ErrProvider
	}
	body, err := generationBody(feature, preview, images)
	if err != nil {
		return Output{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, lifeEndpoint, bytes.NewReader(body))
	if err != nil {
		return Output{}, ErrProvider
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("x-goog-api-key", g.Key)
	client := http.Client{Transport: g.Transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return Output{}, ctx.Err()
		}
		return Output{}, errors.Join(ErrProvider, aitask.ErrUnknown)
	}
	out, err := readGeneration(resp, feature)
	if ctx.Err() != nil {
		return Output{}, ctx.Err()
	}
	return out, err
}

// readGeneration accepts one complete candidate and never copies private reasoning into a draft.
func readGeneration(resp *http.Response, feature Feature) (out Output, err error) {
	defer func() {
		if resp.Body.Close() != nil {
			out, err = Output{}, errors.Join(ErrProvider, aitask.ErrUnknown)
		}
	}()
	if resp.StatusCode != http.StatusOK {
		return Output{}, aitask.ResponseError(resp.StatusCode, ErrProvider)
	}
	const maxBytes = 128 << 10
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxBytes+1))
	if err != nil || len(raw) > maxBytes {
		return Output{}, errors.Join(ErrProvider, aitask.ErrUnknown)
	}
	var reply struct {
		PromptFeedback struct{ BlockReason string }
		Candidates     []struct {
			FinishReason string
			Content      struct {
				Parts []struct {
					Thought bool
					Text    string
				}
			}
		}
		UsageMetadata struct{ PromptTokenCount, CandidatesTokenCount, ThoughtsTokenCount int }
	}
	if json.Unmarshal(raw, &reply) != nil || !utf8.Valid(raw) {
		return Output{}, errors.Join(ErrProvider, aitask.ErrUnknown)
	}
	// A complete but empty envelope is distinct from a blocked or truncated answer.
	if reply.PromptFeedback.BlockReason == "" && len(reply.Candidates) == 0 {
		return Output{}, errors.Join(ErrProvider, aitask.ErrRetry)
	}
	if reply.PromptFeedback.BlockReason != "" || len(reply.Candidates) != 1 || reply.Candidates[0].FinishReason != "STOP" {
		return Output{}, ErrProvider
	}
	var result strings.Builder
	for _, p := range reply.Candidates[0].Content.Parts {
		if !p.Thought {
			result.WriteString(p.Text)
		}
	}
	out, err = parseDraft(feature, result.String())
	usage := reply.UsageMetadata
	if err != nil || usage.PromptTokenCount < 0 || usage.CandidatesTokenCount < 0 || usage.ThoughtsTokenCount < 0 || usage.CandidatesTokenCount > 8192 || usage.ThoughtsTokenCount > 8192 || usage.PromptTokenCount > 1<<20 {
		return Output{}, errors.Join(ErrProvider, aitask.ErrRetry)
	}
	out.InputTokens = usage.PromptTokenCount
	out.OutputTokens = usage.CandidatesTokenCount + usage.ThoughtsTokenCount
	return out, nil
}
