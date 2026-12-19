package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"com.anki.loomi/server/internal/analysis"
	"com.anki.loomi/server/internal/life"
)

// Each query returns only the fields permitted in a preview. Neither raw coordinates
// nor quoted records, health cards, attachments or media URLs are candidates.
type sourceQuery struct {
	kind, label, query string
	tools              []life.Feature
}

var sourceQueries = []sourceQuery{
	{"post", "动态", `SELECT id,created_at,coalesce(title,'')||' '||coalesce(content_md,''),'' FROM plaza_posts WHERE couple_id=?1`, []life.Feature{life.Review, life.Memoir, life.Surprise}},
	{"wish", "心愿", `SELECT id,created_at,title||CASE WHEN done THEN '（已完成）' ELSE '' END,'' FROM wish_items WHERE couple_id=?1`, []life.Feature{life.Review, life.Memoir, life.Date, life.Surprise, life.Wish}},
	{"footprint", "足迹", `SELECT id,created_at,title,'' FROM footprints WHERE couple_id=?1`, []life.Feature{life.Review, life.Memoir, life.Date}},
	{"anniversary", "纪念日", `SELECT id,created_at,title||' '||CASE WHEN calendar_type='lunar' THEN printf('农历%d月%d日',lunar_month,lunar_day) ELSE date_str END,'' FROM anniversaries WHERE couple_id=?1`, []life.Feature{life.Review, life.Memoir, life.Date, life.Surprise}},
	{"photo", "相册", `SELECT p.media_id,max(p.created_at),p.caption,m.storage_path FROM plaza_album_photos p JOIN media_assets m ON m.id=p.media_id AND m.couple_id=p.couple_id WHERE p.couple_id=?1 AND m.mime_type LIKE 'image/%' GROUP BY p.media_id`, []life.Feature{life.Memoir}},
	{"question", "双答", `SELECT q.id,q.created_at,q.title||char(10)||'我：'||a.content||char(10)||'对方：'||b.content,''
 FROM daily_questions q JOIN daily_answers a ON a.question_id=q.id AND a.couple_id=q.couple_id AND a.author_id=?2
 JOIN daily_answers b ON b.question_id=q.id AND b.couple_id=q.couple_id AND b.author_id<>?2 WHERE q.couple_id=?1`, []life.Feature{life.Reflect}},
	{"message", "聊天", `SELECT id,created_at,CASE WHEN sender_id=?2 THEN '我：' ELSE '对方：' END||content_md,'' FROM messages
 WHERE couple_id=?1 AND recalled_at IS NULL AND bot_card IS NULL AND msg_type IN ('text','markdown') AND trim(content_md)<>'' AND content_md<>'[[loomi:nudge]]'
 AND NOT EXISTS(SELECT 1 FROM cycle_chat_cards WHERE message_id=messages.id)`, []life.Feature{life.Chat, life.Receipt, life.Memoir, life.Review}},
}

var sourceLinks = regexp.MustCompile(`(?i)(?:https?://|loomi://|content://|file://)\S+`)

// material is transient. Only the bounded index and the exact chosen preview leave this package.
type material struct {
	life.Source
	content, path string
	tools         []life.Feature
}

func (s lifeSession) readSources(ctx context.Context, t *sql.Tx, q sourceQuery) (list []material, err error) {
	args := []any{s.cid}
	if strings.Contains(q.query, "?2") {
		args = append(args, s.uid)
	}
	suffix := " ORDER BY 2 DESC,1 LIMIT 100"
	if day := s.state.OnDay; day != nil {
		// Date filtering precedes aggregation, including repeat uploads of one photo.
		args = []any{s.cid, s.uid, day.Date}
		suffix = " ORDER BY 2 DESC,1"
	}
	rows, err := t.QueryContext(ctx, q.query+suffix, args...)
	if err != nil {
		return nil, err
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var m material
		var at sql.NullInt64
		var content, path sql.NullString
		if err = rows.Scan(&m.ID, &at, &content, &path); err != nil {
			return nil, err
		}
		if m.ID == "" || q.kind == "photo" && path.String == "" {
			continue
		}
		m.tools = q.tools
		m.Kind = q.kind
		if s.state.OnDay != nil {
			m.At = at.Int64
		}
		m.path = path.String
		when := time.Unix(at.Int64, 0).In(analysis.Beijing).Format(time.DateOnly)
		caption := s.identity.text(sourceLinks.ReplaceAllString(content.String, "[链接已省略]"))
		if caption == "" && q.kind != "photo" {
			continue
		}
		m.content = fmt.Sprintf("%s（%s）：%s", q.label, when, caption)
		label, _, _ := strings.Cut(m.content, "\n")
		if utf8.RuneCountInString(label) > 48 {
			label = string([]rune(label)[:48]) + "…"
		}
		m.Label = label
		list = append(list, m)
	}
	return list, rows.Err()
}

// index filters chat before any message lookup and rejects ambiguous IDs.
func (s *lifeSession) index(ctx context.Context, t *sql.Tx) (map[string]material, error) {
	all := make(map[string]material)
	s.state.Sources = []life.Source{}
	queries := sourceQueries
	if s.state.OnDay != nil {
		queries = dayQueries
	}
	for _, query := range queries {
		items, err := s.readSources(ctx, t, query)
		if err != nil {
			return nil, err
		}
		for _, m := range items {
			if _, exists := all[m.ID]; exists {
				return nil, errLifeSource
			}
			all[m.ID] = m
			s.state.Sources = append(s.state.Sources, m.Source)
		}
	}
	return all, nil
}

// reviewStats covers a completed Beijing week, month or year. No individual text is queried.
func (s lifeSession) reviewStats(ctx context.Context, t *sql.Tx, period string) (string, error) {
	local := s.now.In(analysis.Beijing)
	var start, end time.Time
	switch period {
	case "week":
		end = time.Unix(analysis.Monday(local), 0).In(analysis.Beijing)
		start = end.AddDate(0, 0, -7)
	case "month":
		end = time.Date(local.Year(), local.Month(), 1, 0, 0, 0, 0, analysis.Beijing)
		start = end.AddDate(0, -1, 0)
	case "year":
		end = time.Date(local.Year(), 1, 1, 0, 0, 0, 0, analysis.Beijing)
		start = end.AddDate(-1, 0, 0)
	default:
		return "", errLifeSource
	}
	var messages, nudges, photos, posts, places, wishes, completed int
	err := t.QueryRowContext(ctx, `SELECT count(*),count(*) FILTER(WHERE content_md='[[loomi:nudge]]'),
 (SELECT count(DISTINCT media_id) FROM plaza_album_photos WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3),
 (SELECT count(*) FROM plaza_posts WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3),
 (SELECT count(*) FROM footprints WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3),
 (SELECT count(*) FROM wish_items WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3),
 (SELECT count(*) FROM wish_items WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3 AND done=1)
 FROM messages WHERE couple_id=?1 AND created_at>=?2 AND created_at<?3 AND recalled_at IS NULL AND bot_card IS NULL`, s.cid, start.Unix(), end.Unix()).Scan(&messages, &nudges, &photos, &posts, &places, &wishes, &completed)
	return fmt.Sprintf("北京时间 %s 至 %s；消息 %d 条（含想你 %d 次），相册照片 %d 张，动态 %d 条，足迹 %d 个，新增心愿 %d 个（其中现已完成 %d 个）。", start.Format(time.DateOnly), end.AddDate(0, 0, -1).Format(time.DateOnly), messages, nudges, photos, posts, places, wishes, completed), err
}

// dateContext never includes a city, coordinates or expired presence.
func (s lifeSession) dateContext(ctx context.Context, t *sql.Tx) (string, error) {
	var next, weather string
	err := t.QueryRowContext(ctx, `SELECT coalesce(next_meeting_date,''),coalesce((SELECT weather_summary||printf(' %.1f°C',temp_c)
 FROM partner_presence WHERE couple_id=?1 AND user_id<>?2 AND location_mode<>'off'
 AND sampled_at>?3 AND weather_summary<>''),'') FROM couples WHERE id=?1`, s.cid, s.uid, s.now.Unix()-locationTTL).Scan(&next, &weather)
	var out string
	if next != "" {
		out += "\n见面日：" + next
	}
	if weather != "" {
		out += "\n当前共享天气：" + weather
	}
	return out, err
}

// lifeInput is not persisted. Album files are resolved only after a confirmed reservation.
type lifeInput struct {
	text          string
	photos, paths []string
	messages      []string // Only the explicitly selected message IDs, for the final recall check.
}

func (s lifeSession) prepareLife(ctx context.Context, t *sql.Tx, r rule, q life.Request, all map[string]material) (lifeInput, error) {
	in := lifeInput{photos: []string{}}
	if (q.OnDay != nil && len(q.IDs) == 0) || len(q.IDs) > 12 || len(q.Images) > 4 || utf8.RuneCountInString(q.Text) > 2000 || utf8.RuneCountInString(q.Style) > 80 ||
		(q.Feature != life.Review && q.Period != "") || len(q.Images) > 0 && (q.Feature != life.Memoir && q.Feature != life.Receipt) {
		return in, errLifeSource
	}
	fields := []string{r.name + " · 北京日期 " + s.now.In(analysis.Beijing).Format(time.DateOnly)}
	switch q.Feature {
	case life.Review:
		v, e := s.reviewStats(ctx, t, q.Period)
		if e != nil {
			return in, e
		}
		fields = append(fields, v)
	case life.Date:
		v, e := s.dateContext(ctx, t)
		if e != nil {
			return in, e
		}
		if v != "" {
			fields = append(fields, strings.TrimSpace(v))
		}
	case life.Reflect:
		if len(q.IDs) != 1 {
			return in, errLifeSource
		}
	case life.Chat, life.Receipt:
		if strings.TrimSpace(q.Text) == "" && len(q.IDs)+len(q.Images) == 0 {
			return in, errLifeSource
		}
	}
	if q.Style != "" {
		fields = append(fields, "偏好："+s.identity.text(q.Style))
	}
	if q.Text != "" {
		text := s.identity.text(q.Text)
		if text == "" {
			return in, errLifeSource
		}
		fields = append(fields, "补充："+text)
	}
	for i, k := range q.IDs {
		m, ok := all[k]
		if !ok || !slices.Contains(m.tools, r.key) || slices.Contains(q.IDs[:i], k) {
			return in, errLifeSource
		}
		fields = append(fields, m.content)
		if m.Kind == "message" {
			in.messages = append(in.messages, m.ID)
		}
		if m.Kind == "photo" {
			in.photos = append(in.photos, k)
			in.paths = append(in.paths, m.path)
		}
	}
	// Shared album IDs authorize access, never direct upload of the unmasked source file.
	if len(q.AlbumImages) != len(in.photos) {
		return in, errLifeSource
	}
	if n := len(in.paths) + len(q.Images); n > 4 {
		return in, errLifeSource
	} else if n > 0 {
		fields = append(fields, fmt.Sprintf("随附 %d 张已选图片", n))
	}
	in.text = s.identity.text(strings.Join(fields, "\n"))
	if utf8.RuneCountInString(in.text) > 12000 {
		return in, errLifeSource
	}
	return in, nil
}
