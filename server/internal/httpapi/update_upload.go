package httpapi

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"time"

	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/updates"
	"github.com/gin-gonic/gin"
)

const (
	maxUpdateBytes   = 512 << 20
	maxEnvelopeBytes = 64 << 10
)

// upload authenticates before reading the body. Stage on the destination
// filesystem so a verified artifact can be renamed without buffering the APK.
func (u updateRoutes) upload(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	token, ok := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	if !ok {
		return nil, store.Unauthorized
	}
	if strings.HasPrefix(token, "draft_") {
		if err := u.db.CheckUploadToken(ctx, token); err != nil {
			return nil, err
		}
	} else {
		u.api.authorized(c)
		if c.IsAborted() {
			return nil, nil
		}
		if user(c).Role != "admin" {
			return nil, store.Forbidden
		}
		token = ""
	}
	// Extend deadlines only after authentication so larger packages can traverse FRP.
	ctrl := http.NewResponseController(c.Writer)
	deadline := time.Now().Add(15 * time.Minute)
	if err := ctrl.SetReadDeadline(deadline); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return nil, fmt.Errorf("set upload deadline: %w", err)
	}
	if err := ctrl.SetWriteDeadline(deadline.Add(10 * time.Second)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return nil, fmt.Errorf("set upload response deadline: %w", err)
	}
	if err := os.MkdirAll(u.dir, 0700); err != nil {
		return nil, fmt.Errorf("create update directory: %w", err)
	}
	f, err := os.CreateTemp(u.dir, ".upload-")
	if err != nil {
		return nil, fmt.Errorf("stage upload: %w", err)
	}
	defer func() {
		if e := os.Remove(f.Name()); e != nil && !errors.Is(e, os.ErrNotExist) {
			slog.Warn("update staging cleanup failed")
		}
	}()
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, maxUpdateBytes+(1<<20))
	item, parseErr := u.readUpdate(c.Request, f)
	if err := f.Close(); err != nil {
		return nil, fmt.Errorf("close staged artifact: %w", err)
	}
	if errors.Is(parseErr, updates.ErrUnconfigured) {
		return nil, unavailable
	}
	if parseErr != nil {
		return nil, parseErr
	}
	id, err := u.db.SaveDraft(ctx, item, f.Name(), token)
	return gin.H{"id": id}, err
}

// readUpdate accepts arbitrary multipart order while rejecting duplicate parts,
// unknown fields and partial files. Names supplied by uploaders never reach disk.
func (u updateRoutes) readUpdate(r *http.Request, f *os.File) (updates.Item, error) {
	reader, err := r.MultipartReader()
	if err != nil {
		return updates.Item{}, store.Bad
	}
	fields := map[string][]byte{}
	h := sha256.New()
	var size int64
	for {
		p, err := reader.NextPart()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return updates.Item{}, store.Bad
		}
		name := p.FormName()
		if _, exists := fields[name]; exists {
			return updates.Item{}, store.Bad
		}
		switch name {
		case "config", "withdrawal", "channel":
			value, e := io.ReadAll(io.LimitReader(p, maxEnvelopeBytes+1))
			if e != nil || len(value) == 0 || len(value) > maxEnvelopeBytes {
				return updates.Item{}, store.Bad
			}
			fields[name] = value
		case "file":
			size, err = io.Copy(io.MultiWriter(f, h), io.LimitReader(p, maxUpdateBytes+1))
			if err != nil || size <= 0 || size > maxUpdateBytes {
				return updates.Item{}, store.Bad
			}
			fields[name] = nil
		default:
			return updates.Item{}, store.Bad
		}
	}
	if err := r.Context().Err(); err != nil {
		return updates.Item{}, err
	}
	return updates.Verify(fields["config"], fields["withdrawal"], u.pins, string(fields["channel"]), hex.EncodeToString(h.Sum(nil)), size)
}
