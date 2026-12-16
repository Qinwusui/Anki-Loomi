package httpapi

import (
	"bufio"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"errors"
	"fmt"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// sniffMedia extends http.DetectContentType with ISO-BMFF (HEIC/AVIF/M4A/MP4) box inspection.
func sniffMedia(head []byte) string {
	mime := http.DetectContentType(head)
	if strings.HasPrefix(mime, "image/") || strings.HasPrefix(mime, "audio/") || strings.HasPrefix(mime, "video/") || mime == "application/ogg" {
		return mime
	}
	if len(head) >= 12 && string(head[4:8]) == "ftyp" {
		brand := string(head[8:12])
		switch brand {
		case "heic", "heix", "hevc", "hevx", "mif1", "msf1":
			return "image/heic"
		case "avif", "avis":
			return "image/avif"
		case "M4A ":
			return "audio/mp4"
		case "mp41", "mp42", "isom", "iso2", "qt  ":
			return "video/mp4"
		}
	}
	return mime
}

// upload streams a multipart file to a server-generated path, never trusting client filenames.
func (a *API) upload(c *gin.Context) (any, error) {
	ctx := c.Request.Context()
	uid := user(c).ID
	var cid string
	if e := a.Pairs.Within(ctx, uid, true, func(g store.Group) error { cid = g.Pair.ID; return nil }); e != nil {
		return nil, e
	}
	const limit = 64 << 20
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, limit+65536)
	r, e := c.Request.MultipartReader()
	if e != nil {
		return nil, store.Bad
	}
	part, e := r.NextPart()
	if e != nil || part.FormName() != "file" {
		return nil, store.Bad
	}
	defer part.Close()
	reader := bufio.NewReader(part)
	head, e := reader.Peek(512)
	if e != nil && !errors.Is(e, io.EOF) || len(head) == 0 {
		return nil, store.Bad
	}
	mime := sniffMedia(head)
	if !strings.HasPrefix(mime, "image/") && !strings.HasPrefix(mime, "audio/") && !strings.HasPrefix(mime, "video/") && mime != "application/ogg" {
		return nil, store.Bad
	}
	mid := uuid.NewString()
	path := filepath.Join(a.Config.DataDir, "media", mid)
	f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if e != nil {
		return nil, e
	}
	committed := false
	defer func() {
		if !committed {
			if err := os.Remove(path); err != nil {
				slog.Warn("media cleanup failed")
			}
		}
	}()
	n, e := io.Copy(f, io.LimitReader(reader, limit+1))
	closeErr := f.Close()
	if e != nil || n > limit {
		return nil, store.Bad
	}
	if closeErr != nil {
		return nil, closeErr
	}
	e = a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
		if g.Pair.ID != cid {
			return store.Forbidden
		}
		return g.Chat.Attach(ctx, store.Media{ID: mid, MimeType: mime, SizeBytes: n, StoragePath: mid})
	})
	if e != nil {
		return nil, e
	}
	committed = true
	return gin.H{"id": mid, "size_bytes": n, "mime_type": mime}, nil
}
func (a *API) asset(c *gin.Context) (store.Media, string, error) {
	ctx := c.Request.Context()
	var m store.Media
	var cid string
	e := a.Pairs.Within(ctx, user(c).ID, false, func(g store.Group) error {
		cid = g.Pair.ID
		var err error
		m, err = g.Attachments.Download(ctx, c.Param("id"))
		return err
	})
	return m, cid, e
}
func (a *API) sign(c *gin.Context) (any, error) {
	m, cid, e := a.asset(c)
	if e != nil {
		return nil, e
	}
	exp := time.Now().Unix() + 900
	sig := crypto.SignMedia(a.Config.Master, cid, m.ID, exp)
	return gin.H{"url": fmt.Sprintf("/api/v1/media/download/%s?expires_at=%d&signature=%s", m.ID, exp, sig), "expires_at": exp}, nil
}
func (a *API) download(c *gin.Context) (any, error) {
	m, cid, e := a.asset(c)
	if e != nil {
		return nil, e
	}
	exp, e := number(c, "expires_at")
	if e != nil || !crypto.ValidMedia(a.Config.Master, cid, m.ID, c.Query("signature"), exp, time.Now().Unix()) {
		return nil, store.Forbidden
	}
	f, e := os.Open(filepath.Join(a.Config.DataDir, "media", m.StoragePath))
	if e != nil {
		return nil, store.Missing
	}
	defer f.Close()
	// 仅对已鉴权并验签的下载放宽写超时，给慢速连接留出完整传输时间。
	if e = http.NewResponseController(c.Writer).SetWriteDeadline(time.Now().Add(190 * time.Second)); e != nil && !errors.Is(e, http.ErrNotSupported) {
		return nil, e
	}
	if m.MimeType == "application/octet-stream" {
		c.Header("Content-Disposition", "attachment")
	}
	c.Header("Content-Type", m.MimeType)
	http.ServeContent(c.Writer, c.Request, m.ID, time.Time{}, f)
	return nil, nil
}
