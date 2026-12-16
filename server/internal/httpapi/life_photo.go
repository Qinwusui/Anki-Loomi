package httpapi

import (
	"bytes"
	"context"
	"encoding/base64"
	"image"
	_ "image/gif" // Register first-frame decoding for album GIFs.
	"image/jpeg"
	_ "image/png" // Register PNG album images.
	"io"
	"os"
	"path/filepath"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// lifePhoto resolves a storage key only after the store has checked album ownership.
func (a *API) lifePhoto(ctx context.Context, name string) (result string, err error) {
	if err := ctx.Err(); err != nil {
		return "", err
	}
	id, err := uuid.Parse(name)
	if err != nil || id.String() != name {
		return "", store.Bad
	}
	dir := filepath.Join(a.Config.DataDir, "media")
	info, err := os.Lstat(filepath.Join(dir, name))
	if err != nil || !info.Mode().IsRegular() || info.Size() > 16<<20 {
		return "", store.Bad
	}
	file, err := os.OpenInRoot(dir, name)
	if err != nil {
		return "", store.Bad
	}
	defer func() {
		if file.Close() != nil && err == nil {
			result, err = "", store.Bad
		}
	}()
	actual, err := file.Stat()
	if err != nil || !os.SameFile(actual, info) {
		return "", store.Bad
	}
	// Bound decoded memory before allocating a bitmap. Never forward the source file or its EXIF.
	cfg, _, err := image.DecodeConfig(file)
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || cfg.Width > 24_000_000/cfg.Height {
		return "", store.Bad
	}
	if _, err = file.Seek(0, io.SeekStart); err != nil {
		return "", store.Bad
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	src, _, err := image.Decode(file)
	if err != nil || src.Bounds().Dx() != cfg.Width || src.Bounds().Dy() != cfg.Height {
		return "", store.Bad
	}
	return lifeThumbnail(ctx, src)
}

// lifeThumbnail samples pixel centers and keeps both dimensions at most 1024 pixels.
func lifeThumbnail(ctx context.Context, src image.Image) (string, error) {
	bounds := src.Bounds()
	w, h := bounds.Dx(), bounds.Dy()
	edge := max(w, h, 1024)
	tw, th := max(1, w*1024/edge), max(1, h*1024/edge)
	dst := image.NewRGBA(image.Rect(0, 0, tw, th))
	for y := range th {
		if err := ctx.Err(); err != nil {
			return "", err
		}
		sy := bounds.Min.Y + (2*y+1)*h/(2*th)
		for x := range tw {
			sx := bounds.Min.X + (2*x+1)*w/(2*tw)
			dst.Set(x, y, src.At(sx, sy))
		}
	}
	var out bytes.Buffer
	if err := jpeg.Encode(&out, dst, &jpeg.Options{Quality: 80}); err != nil || out.Len() > 1<<20 {
		return "", store.Bad
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(out.Bytes()), nil
}
