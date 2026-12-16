package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"log/slog"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

const (
	maxOriginal = 64 << 20
	maxPreview  = 512 << 10
	maxMeta     = 4 << 10
)

// uploadMeta 的文件名仅作展示，禁止使用客户端路径选择存储位置。
type uploadMeta struct {
	CoupleID   string               `json:"couple_id"`
	ClientID   string               `json:"client_msg_id"`
	Index      *int                 `json:"part_index"`
	Kind       store.AttachmentKind `json:"kind"`
	Name       string               `json:"name"`
	Mime       string               `json:"mime"`
	DurationMS int64                `json:"duration_ms"`
}

var mimePattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9.+_-]*/[a-zA-Z0-9][a-zA-Z0-9.+_-]*$`)

// parseMeta 先校验小型元数据，再允许读取二进制流。
func parseMeta(r *multipart.Reader) (uploadMeta, error) {
	var in uploadMeta
	p, e := r.NextRawPart()
	if e != nil || p.FormName() != "meta" {
		return in, store.Bad
	}
	raw, e := io.ReadAll(io.LimitReader(p, maxMeta+1))
	if e != nil || len(raw) > maxMeta || !utf8.Valid(raw) {
		return in, store.Bad
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(&in) != nil || !errors.Is(d.Decode(new(any)), io.EOF) {
		return in, store.Bad
	}
	key, e := uuid.Parse(in.ClientID)
	if e != nil || key.Version() != 7 || key.Variant() != uuid.RFC4122 || key.String() != in.ClientID || in.CoupleID == "" || in.Index == nil || *in.Index < 0 || *in.Index > 8 || in.DurationMS < 0 {
		return in, store.Bad
	}
	name := strings.TrimSpace(in.Name)
	if name == "" || name == "." || name == ".." || len(in.Name) > 255 || strings.ContainsAny(in.Name, "/\\:*?\"<>|") || strings.ContainsFunc(in.Name, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) {
		return in, store.Bad
	}
	if len(in.Mime) > 127 || !mimePattern.MatchString(in.Mime) {
		return in, store.Bad
	}
	switch in.Kind {
	case store.Image, store.Video, store.File:
		return in, nil
	default:
		return in, store.Bad
	}
}

// sourceMime 仅将可识别的图片、视频作为可内嵌内容提供。普通文件始终作为下载处理。
func sourceMime(kind store.AttachmentKind, head []byte, declared string) (string, error) {
	detected := sniffMedia(head)
	switch kind {
	case store.File:
		return declared, nil
	case store.Image:
		if strings.HasPrefix(detected, "image/") {
			return detected, nil
		}
	case store.Video:
		// ISO-BMFF 的多个品牌可携带相同兼容标记，先判断主品牌。
		if len(head) >= 12 && string(head[4:8]) == "ftyp" {
			brand := string(head[8:12])
			switch {
			case brand == "qt  ":
				return "video/quicktime", nil
			case strings.HasPrefix(brand, "3g2"):
				return "video/3gpp2", nil
			case strings.HasPrefix(brand, "3g"):
				return "video/3gpp", nil
			case brand == "M4V ":
				return "video/mp4", nil
			}
		}
		if bytes.HasPrefix(head, []byte("\x1a\x45\xdf\xa3")) {
			switch {
			case bytes.Contains(head, []byte("matroska")):
				return "video/x-matroska", nil
			case bytes.Contains(head, []byte("webm")):
				return "video/webm", nil
			}
		}
		if len(head) >= 12 && string(head[:4]) == "RIFF" && string(head[8:12]) == "AVI " {
			return "video/x-msvideo", nil
		}
		if strings.HasPrefix(detected, "video/") {
			return detected, nil
		}
	}
	return "", store.Bad
}

// preview 先限制压缩字节和像素尺寸，再确认 JPEG 可完整解码。
func preview(p io.Reader) ([]byte, error) {
	b, e := io.ReadAll(io.LimitReader(p, maxPreview+1))
	if e != nil || len(b) > maxPreview {
		return nil, store.Bad
	}
	cfg, e := jpeg.DecodeConfig(bytes.NewReader(b))
	if e != nil || cfg.Width > 2048 || cfg.Height > 2048 {
		return nil, store.Bad
	}
	if _, e = jpeg.Decode(bytes.NewReader(b)); e != nil {
		return nil, store.Bad
	}
	return b, nil
}

// removeAttachment 清理仅由服务器分配的 UUID 文件，日志不得记录文件路径和名称。
func (a *API) removeAttachment(mid string) {
	if mid == "" {
		return
	}
	e := os.Remove(filepath.Join(a.Config.DataDir, "media", mid))
	if e != nil && !errors.Is(e, os.ErrNotExist) {
		slog.Warn("chat attachment cleanup failed")
	}
}

// writeAttachment 流式写入私有目录。任何错误（包括关闭失败）都撤销已创建的文件。
func (a *API) writeAttachment(ctx context.Context, src io.Reader, limit int64) (string, int64, error) {
	mid := uuid.NewString()
	f, e := os.OpenFile(filepath.Join(a.Config.DataDir, "media", mid), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if e != nil {
		return "", 0, e
	}
	n, e := io.Copy(f, io.LimitReader(src, limit+1))
	closeErr := f.Close()
	if err := ctx.Err(); err != nil {
		e = err
	} else if e != nil || n == 0 || n > limit {
		e = store.Bad
	} else if closeErr != nil {
		e = closeErr
	}
	if e != nil {
		a.removeAttachment(mid)
		return "", 0, e
	}
	return mid, n, nil
}

// uploadAttachment 仅为经过认证的聊天上传放宽超时。读取正文期间不持有数据库事务。
func (a *API) uploadAttachment(c *gin.Context) (any, error) {
	ctx, uid := c.Request.Context(), user(c).ID
	ctrl := http.NewResponseController(c.Writer)
	if e := ctrl.SetReadDeadline(time.Now().Add(180 * time.Second)); e != nil && !errors.Is(e, http.ErrNotSupported) {
		return nil, e
	}
	if e := ctrl.SetWriteDeadline(time.Now().Add(190 * time.Second)); e != nil && !errors.Is(e, http.ErrNotSupported) {
		return nil, e
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, maxOriginal+maxPreview+65536)
	r, e := c.Request.MultipartReader()
	if e != nil {
		return nil, store.Bad
	}
	meta, e := parseMeta(r)
	if e != nil {
		return nil, e
	}
	checkPair := func(g store.Group) error {
		if g.Pair.ID != meta.CoupleID {
			return store.Forbidden
		}
		return nil
	}
	if e = a.Pairs.Within(ctx, uid, true, checkPair); e != nil {
		return nil, e
	}
	p, e := r.NextRawPart()
	if e != nil {
		return nil, store.Bad
	}
	var thumb []byte
	if p.FormName() == "thumb" {
		thumb, e = preview(p)
		if e != nil {
			return nil, e
		}
		p, e = r.NextRawPart()
	}
	if e != nil || p.FormName() != "file" {
		return nil, store.Bad
	}
	reader := bufio.NewReader(p)
	head, e := reader.Peek(512)
	if e != nil && !errors.Is(e, io.EOF) || len(head) == 0 {
		return nil, store.Bad
	}
	part := store.Attachment{Kind: meta.Kind, Name: meta.Name, DurationMS: meta.DurationMS}
	part.Mime, e = sourceMime(meta.Kind, head, meta.Mime)
	if e != nil {
		return nil, e
	}
	part.MediaID, part.SizeBytes, e = a.writeAttachment(ctx, reader, maxOriginal)
	if e != nil {
		return nil, e
	}
	keep := false
	defer func() {
		if !keep {
			a.removeAttachment(part.MediaID)
			a.removeAttachment(part.ThumbID)
		}
	}()
	if _, e = r.NextRawPart(); !errors.Is(e, io.EOF) {
		return nil, store.Bad
	}
	if thumb != nil {
		part.ThumbID, _, e = a.writeAttachment(ctx, bytes.NewReader(thumb), maxPreview)
		if e != nil {
			return nil, e
		}
	}
	var staged store.Attachment
	e = a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
		if err := checkPair(g); err != nil {
			return err
		}
		var err error
		staged, err = g.Attachments.Stage(ctx, meta.ClientID, *meta.Index, part, int64(len(thumb)))
		return err
	})
	keep = e == nil && staged.MediaID == part.MediaID
	return staged, e
}

// sendAttachments 只有首次提交成功才广播消息，重试和失败均不会重复通知。
func (a *API) sendAttachments(c *gin.Context) (any, error) {
	var in struct {
		CoupleID string        `json:"couple_id"`
		Message  store.Message `json:"message"`
		IDs      []string      `json:"media_ids"`
	}
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	ctx, uid := c.Request.Context(), user(c).ID
	var pair store.Pair
	var row store.Row
	var fresh bool
	e := a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
		if g.Pair.ID != in.CoupleID {
			return store.Forbidden
		}
		pair = g.Pair
		var err error
		row, fresh, err = g.Attachments.SendAttachments(ctx, in.Message, in.IDs)
		return err
	})
	if e == nil && fresh {
		a.Hub.Publish(pair, uid, "chat.message", row)
	}
	return row, e
}

// cancelAttachments 提交事务后再删除文件，避免事务回滚留下失效记录。
func (a *API) cancelAttachments(c *gin.Context) (any, error) {
	var in struct {
		CoupleID string `json:"couple_id"`
		ClientID string `json:"client_msg_id"`
	}
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	ctx := c.Request.Context()
	var ids []string
	e := a.Pairs.Within(ctx, user(c).ID, true, func(g store.Group) error {
		if g.Pair.ID != in.CoupleID {
			return store.Forbidden
		}
		var err error
		ids, err = g.Attachments.CancelAttachments(ctx, in.ClientID)
		return err
	})
	if e != nil {
		return nil, e
	}
	for _, mid := range ids {
		a.removeAttachment(mid)
	}
	return gin.H{"ok": true}, nil
}
