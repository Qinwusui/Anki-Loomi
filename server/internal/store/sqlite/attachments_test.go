package sqlite

import (
	"database/sql"
	"errors"
	"github.com/google/uuid"
	"path/filepath"
	"sync"
	"testing"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// TestAttachmentConcurrent 多个提交和一次取消并发，最终只能成功提交一次或完全取消。
func TestAttachmentConcurrent(t *testing.T) {
	d := fixture(t)
	ctx := t.Context()
	for attempt := 0; attempt < 5; attempt++ {
		key, e := uuid.NewV7()
		must(t, e)
		part := store.Attachment{MediaID: id(), ThumbID: id(), Kind: store.Image, Name: "photo.jpg", Mime: "image/jpeg", SizeBytes: 12}
		must(t, d.Within(ctx, "a", true, func(g store.Group) error {
			_, e := g.Attachments.Stage(ctx, key.String(), 0, part, 5)
			return e
		}))
		msg := store.Message{ClientMsgID: key.String(), MsgType: "image", MediaID: part.MediaID}
		var wg sync.WaitGroup
		gate := make(chan struct{})
		var cancelled error
		wg.Go(func() {
			<-gate
			cancelled = d.Within(ctx, "a", true, func(g store.Group) error {
				_, e := g.Attachments.CancelAttachments(ctx, key.String())
				return e
			})
		})
		var errs [4]error
		var fresh [4]bool
		for i := range errs {
			wg.Go(func() {
				<-gate
				errs[i] = d.Within(ctx, "a", true, func(g store.Group) error {
					var e error
					_, fresh[i], e = g.Attachments.SendAttachments(ctx, msg, []string{part.MediaID})
					return e
				})
			})
		}
		close(gate)
		wg.Wait()
		created := 0
		for i, e := range errs {
			if fresh[i] {
				created++
			}
			if cancelled == nil {
				if !errors.Is(e, store.Bad) {
					t.Fatal("send succeeded after cancel")
				}
			} else {
				must(t, e)
			}
		}
		if cancelled == nil && created != 0 || cancelled != nil && (!errors.Is(cancelled, store.Conflict) || created != 1) {
			t.Fatal("invalid final state")
		}
		var assets int
		must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM media_assets WHERE id IN (?,?)", part.MediaID, part.ThumbID).Scan(&assets))
		if assets != created*2 {
			t.Fatal("orphaned attachment")
		}
	}
}

// TestAttachmentMigration 实际升级含旧附件的 v9 数据库，原消息、旧媒体和序号均应保留。
func TestAttachmentMigration(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "v9.db")
	old, e := sql.Open("sqlite", path)
	must(t, e)
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006, migration007, migration008, migration009} {
		_, e = old.ExecContext(ctx, migration)
		must(t, e)
	}
	_, e = old.ExecContext(ctx, `INSERT INTO users(id,email,password_hash,gender,created_at) VALUES('a','a',?,'female',0),('b','b',?,'male',0);
 INSERT INTO couples(id,user_a_id,user_b_id,status,created_at) VALUES('ab','a','b','active',0);
 INSERT INTO media_assets(id,couple_id,uploader_id,mime_type,size_bytes,storage_path,duration_sec) VALUES('m','ab','b','image/png',7,'m',0);
 INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,media_id,created_at) VALUES('legacy','ab','b','client',1,'image','m',1)`, crypto.Opaque(), crypto.Opaque())
	must(t, e)
	must(t, old.Close())
	d, e := Open(ctx, path, config.Config{})
	must(t, e)
	t.Cleanup(func() { must(t, d.Close()) })
	must(t, d.Within(ctx, "a", false, func(g store.Group) error {
		history, e := g.Chat.History(ctx, 0)
		if e != nil {
			return e
		}
		if len(history) != 1 || history[0]["media_id"] != "m" || history[0]["seq"] != int64(1) || history[0]["attachments_json"] != nil {
			t.Fatal("legacy message changed")
		}
		media, e := g.Attachments.Download(ctx, "m")
		if e == nil && media.SizeBytes != 7 {
			t.Fatal("legacy media changed")
		}
		return e
	}))
}
