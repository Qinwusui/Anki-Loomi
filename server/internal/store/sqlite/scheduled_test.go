package sqlite

import (
	"errors"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestScheduledRace verifies v25 upgrades, replay, atomic dispatch and the late cutoff.
func TestScheduledRace(t *testing.T) {
	old, ctx := fixture(t), t.Context()
	_, err := old.db.ExecContext(ctx, "DROP TRIGGER clear_scheduled; DROP TABLE scheduled; PRAGMA user_version=25")
	must(t, err)
	path := filepath.Join(t.TempDir(), "old.db")
	must(t, old.Backup(ctx, path))
	d, err := Open(ctx, path, config.Config{Master: old.key})
	must(t, err)
	defer func() { must(t, d.Close()) }()
	now := time.Now().Unix()
	d.now = func() time.Time { return time.Unix(now, 0) }
	key := func() string { return uuid.Must(uuid.NewV7()).String() }
	x := store.ScheduleChange{ID: key(), Action: "create", Kind: "text", Body: "secret", Due: now + 60}
	apply := func(v store.ScheduleChange) error {
		return d.Within(ctx, "a", true, func(g store.Group) error {
			v.Couple = g.Pair.ID
			_, e := g.Scheduled.ChangeSchedule(ctx, v)
			return e
		})
	}
	must(t, apply(x))
	if !errors.Is(apply(x), store.Conflict) {
		t.Fatal("replay")
	}
	var broadcasts atomic.Int32
	flush := func() error {
		return d.FlushScheduled(ctx, func(store.Pair, string, string, any) { broadcasts.Add(1) })
	}
	must(t, flush())
	if broadcasts.Load() != 0 {
		t.Fatal("early")
	}
	x.Action = "move"
	x.Revision = 1
	x.Due++
	must(t, apply(x))
	if !errors.Is(apply(x), store.Conflict) {
		t.Fatal("stale")
	}
	y := store.ScheduleChange{ID: key(), Action: "create", Kind: "text", Body: "later", Due: x.Due - 1}
	must(t, apply(y))
	now = x.Due + 1800
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if e := flush(); e != nil {
				t.Error(e)
			}
		})
	}
	wg.Wait()
	if broadcasts.Load() != 1 {
		t.Fatal("duplicate or incorrect 30 minute cutoff")
	}
	y.Action = "move"
	y.Revision = 1
	y.Due = now + 1
	must(t, apply(y))
	now++
	y.Action = "cancel"
	y.Revision = 2
	var cancelled atomic.Bool
	wg.Go(func() {
		e := apply(y)
		cancelled.Store(e == nil)
		if e != nil && !errors.Is(e, store.Conflict) {
			t.Error(e)
		}
	})
	wg.Go(func() {
		if e := flush(); e != nil {
			t.Error(e)
		}
	})
	wg.Wait()
	if cancelled.Load() != (broadcasts.Load() == 1) {
		t.Fatal("cancel and send both won or both lost")
	}
}

// TestScheduledMedia covers protected staging, atomic visibility and cleanup after the pair is archived.
func TestScheduledMedia(t *testing.T) {
	d, ctx := fixture(t), t.Context()
	now := time.Now().Unix()
	d.now = func() time.Time { return time.Unix(now, 0) }
	var cid string
	stage := func(kind string) string {
		id := uuid.Must(uuid.NewV7()).String()
		media := uuid.NewString()
		must(t, d.Within(ctx, "a", true, func(g store.Group) error {
			cid = g.Pair.ID
			part := store.Attachment{MediaID: media, Kind: store.File, Name: "clip.mp4", Mime: "audio/mp4", SizeBytes: 20}
			if kind == "image" {
				part.Kind = store.Image
				part.Mime = "image/png"
			}
			if _, e := g.Attachments.Stage(ctx, id, 0, part, 0); e != nil {
				return e
			}
			_, e := g.Scheduled.ChangeSchedule(ctx, store.ScheduleChange{ID: id, Couple: cid, Action: "create", Kind: kind, Media: media, Due: now + 1})
			return e
		}))
		must(t, d.Within(ctx, "a", true, func(g store.Group) error {
			if _, e := g.Attachments.CancelAttachments(ctx, id); !errors.Is(e, store.Conflict) {
				t.Fatal("bypassed scheduled cancellation")
			}
			return nil
		}))
		return media
	}
	ids := []string{stage("image"), stage("voice"), stage("file")}
	var messages int
	send := func(p store.Pair, uid, topic string, payload any) {
		if p.ID != cid || uid != "a" || topic != "chat.message" {
			t.Fatal("wrong destination")
		}
		messages++
	}
	checkDownload := func(allowed bool) {
		must(t, d.Within(ctx, "b", false, func(g store.Group) error {
			for _, mid := range ids {
				_, e := g.Attachments.Download(ctx, mid)
				if allowed != (e == nil) {
					t.Fatal("incorrect attachment visibility")
				}
			}
			return nil
		}))
	}
	checkDownload(false)
	now++
	must(t, d.FlushScheduled(ctx, send))
	checkDownload(true)
	if messages != 3 {
		t.Fatal("missing media")
	}
	pending := stage("image")
	_, e := d.db.ExecContext(ctx, "UPDATE couples SET status='cooling_off',cooling_until=? WHERE id=?", now+60, cid)
	must(t, e)
	now++
	must(t, d.FlushScheduled(ctx, send))
	now += 61
	must(t, d.Expire(ctx))
	must(t, d.FlushScheduled(ctx, send))
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM scheduled").Scan(&count))
	if count != 0 || messages != 3 {
		t.Fatal("archived schedules must disappear")
	}
	var deleted []string
	must(t, d.ClearArchivedParts(ctx, func(id string) { deleted = append(deleted, id) }))
	if len(deleted) != 1 || deleted[0] != pending {
		t.Fatal("unexpected cleanup")
	}
}
