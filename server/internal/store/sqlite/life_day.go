package sqlite

import (
	"context"
	"database/sql"
	"time"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// dayQueries project the minimum fields needed for selection. Match month and
// day directly so leap days never roll over. Filter prior to grouping by media.
const dayFilter = `strftime('%Y',created_at,'unixepoch','+8 hours') < substr(?3,1,4)
 AND strftime('%m-%d',created_at,'unixepoch','+8 hours') = substr(?3,6)`

var dayQueries = []sourceQuery{
	{"footprint", "共同足迹", `SELECT id,created_at,title,'' FROM footprints WHERE couple_id=?1
 AND ` + dayFilter, []life.Feature{life.Memoir}},
	{"photo", "相册", `SELECT p.media_id,max(p.created_at),p.caption,m.storage_path FROM plaza_album_photos p
 JOIN media_assets m ON m.id=p.media_id AND m.couple_id=p.couple_id AND m.mime_type LIKE 'image/%'
 JOIN plaza_albums a ON a.id=p.album_id AND a.couple_id=p.couple_id
 WHERE p.couple_id=?1 AND strftime('%Y',p.created_at,'unixepoch','+8 hours') < substr(?3,1,4)
 AND strftime('%m-%d',p.created_at,'unixepoch','+8 hours') = substr(?3,6) GROUP BY p.media_id`, []life.Feature{life.Memoir}},
	{"message", "聊天", `SELECT id,created_at,CASE WHEN sender_id=?2 THEN '我：' ELSE '对方：' END||content_md,'' FROM messages
 WHERE couple_id=?1 AND recalled_at IS NULL AND bot_card IS NULL AND bot_key IS NULL AND msg_type IN ('text','markdown')
 AND trim(content_md)<>'' AND content_md<>'[[loomi:nudge]]' AND quote_msg_id IS NULL AND quote_question_id IS NULL
 AND quote_post_id IS NULL AND quote_tx_id IS NULL AND media_id IS NULL AND attachments_json IS NULL
 AND NOT EXISTS(SELECT 1 FROM detached_replies WHERE message=messages.id)
 AND EXISTS(SELECT 1 FROM couples c WHERE c.id=?1 AND sender_id IN(c.user_a_id,c.user_b_id))
 AND NOT EXISTS(SELECT 1 FROM cycle_chat_cards WHERE message_id=messages.id)
 AND ` + dayFilter, []life.Feature{life.Memoir}},
}

// scopeDay binds the authenticated login, not just the user, on each pass.
func (s *lifeSession) scopeDay(ctx context.Context, t *sql.Tx, q life.Request) error {
	day := q.OnDay
	if day == nil {
		if q.Action == "on_day" {
			return store.Bad
		}
		return nil
	}
	date, err := time.Parse(time.DateOnly, day.Date)
	if err != nil || date.Year() < 1 || date.Year() > s.now.In(analysis.Beijing).Year() || q.Feature != life.Memoir || len(q.Images) > 0 || q.Text != "" || q.Style != "" || q.Period != "" {
		return store.Bad
	}
	switch q.Action {
	case "preview", "confirm":
		// An empty selection is rejected during preparation, just like a missing ID.
	case "on_day", "status", "cancel":
		if q.Action == "cancel" && day.Testing != s.state.Testing {
			return store.Conflict
		}
		if len(q.IDs) != 0 || len(q.AlbumImages) != 0 {
			return store.Bad
		}
	default:
		return store.Bad
	}
	if day.Pair != s.cid || q.Session == "" {
		return store.Forbidden
	}
	var live bool
	err = t.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM user_sessions WHERE id=? AND user_id=? AND revoked_at IS NULL AND expires_at>?)`, q.Session, s.uid, s.now.Unix()).Scan(&live)
	if err != nil {
		return err
	}
	if !live {
		return store.Forbidden
	}
	s.state.OnDay = day
	return nil
}

// checkDayResult runs inside the publication transaction. Re-signing the current
// projection guards against album deletion, changed captions and recalled text.
func (d *DB) checkDayResult(ctx context.Context, t *sql.Tx, s *lifeSession, q life.Request) error {
	if err := s.scopeDay(ctx, t, q); err != nil {
		return err
	}
	index, err := s.index(ctx, t)
	if err != nil {
		return err
	}
	for _, r := range rules {
		if r.key == life.Memoir {
			in, e := s.prepareLife(ctx, t, r, q, index)
			if e != nil {
				return e
			}
			_, e = d.authorizeLife(*s, r, q, in)
			return e
		}
	}
	return errLifeSource
}
