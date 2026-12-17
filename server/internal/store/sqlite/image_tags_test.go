package sqlite

import (
	"testing"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestChatImageTags checks sender authorization, immutable labels and cleanup on recall.
func TestChatImageTags(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	key, err := uuid.NewV7()
	must(t, err)
	part := store.Attachment{MediaID: id(), Kind: store.Image, Name: "photo.jpg", Mime: "image/jpeg", SizeBytes: 12}
	var mid, cid string
	must(t, d.Within(ctx, "a", true, func(g store.Group) error {
		cid = g.Pair.ID
		if _, e := g.Attachments.Stage(ctx, key.String(), 0, part, 0); e != nil {
			return e
		}
		row, _, e := g.Attachments.SendAttachments(ctx, store.Message{ClientMsgID: key.String(), MsgType: "image", MediaID: part.MediaID}, []string{part.MediaID})
		if e == nil {
			mid = row["id"].(string)
		}
		return e
	}))
	submit := func(uid, tag string) error { return d.SaveImageTags(ctx, uid, cid, key.String(), []string{tag}) }
	if submit("a", "电话123") == nil || submit("b", "海边") == nil || submit("c", "海边") == nil {
		t.Fatal("accepted unauthorized labels")
	}
	must(t, submit("a", "海边"))
	must(t, submit("a", "海边"))
	if submit("a", "蛋糕") == nil {
		t.Fatal("mutated image tags")
	}
	must(t, d.Within(ctx, "a", true, func(g store.Group) error { return g.Chat.Recall(ctx, mid) }))
	if submit("a", "海边") == nil {
		t.Fatal("tagged recalled message")
	}
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM chat_image_tags").Scan(&count))
	if count != 0 {
		t.Fatal("tags survived recall")
	}
}
