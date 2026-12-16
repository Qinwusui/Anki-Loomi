package store

import "context"

// AttachmentKind 是上传时的业务类型，文件即使包含音视频内容也按通用文件保存。
type AttachmentKind string

const (
	Image AttachmentKind = "image"
	Video AttachmentKind = "video"
	File  AttachmentKind = "file"
)

// Attachment 保存服务端确认的附件元数据，不向客户端暴露物理存储路径。
type Attachment struct {
	MediaID    string         `json:"media_id"`
	ThumbID    string         `json:"thumb_id"`
	Kind       AttachmentKind `json:"kind"`
	Name       string         `json:"name"`
	Mime       string         `json:"mime"`
	SizeBytes  int64          `json:"size_bytes"`
	DurationMS int64          `json:"duration_ms"`
}

// Attachments 在当前用户和配对的事务中完成暂存、提交、取消与受控读取。
type Attachments interface {
	Stage(context.Context, string, int, Attachment, int64) (Attachment, error)
	SendAttachments(context.Context, Message, []string) (Row, bool, error)
	CancelAttachments(context.Context, string) ([]string, error)
	Download(context.Context, string) (Media, error)
}
