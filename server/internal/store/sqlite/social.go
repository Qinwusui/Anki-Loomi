package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
)

func (s *scope) Posts(ctx context.Context, p *store.Post) (store.Rows, error) {
	const q = "SELECT id,couple_id,author_id,title,content_md,media_ids_json,location_name,mood,weather,pinned,updated_at,created_at FROM plaza_posts WHERE couple_id=?"
	if p == nil {
		return list(ctx, s.t, q+" ORDER BY pinned DESC, rowid DESC", s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if p.MediaIDsJSON != "" {
		if e := json.Unmarshal([]byte(p.MediaIDsJSON), &p.MediaIDs); e != nil {
			return nil, store.Bad
		}
	}
	if p.MediaIDs == nil {
		p.MediaIDs = []string{}
	}
	if len(p.MediaIDs) > 20 || p.ContentMD == "" && p.Title == "" && len(p.MediaIDs) == 0 {
		return nil, store.Bad
	}
	for _, mid := range p.MediaIDs {
		if _, e := s.Media(ctx, mid); e != nil {
			return nil, e
		}
	}
	media, e := json.Marshal(p.MediaIDs)
	if e != nil {
		return nil, e
	}
	pinned := 0
	if p.Pinned != nil && *p.Pinned {
		pinned = 1
	}
	pid := id()
	if e = exec(ctx, s.t, "INSERT INTO plaza_posts(id,couple_id,author_id,title,content_md,media_ids_json,location_name,mood,weather,pinned,updated_at,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
		pid, s.cid, s.uid, p.Title, p.ContentMD, string(media), p.LocationName, p.Mood, p.Weather, pinned, s.now, s.now); e != nil {
		return nil, e
	}
	return list(ctx, s.t, q+" AND id=?", s.cid, pid)
}

func (s *scope) UpdatePost(ctx context.Context, pid string, p *store.Post) (store.Rows, error) {
	if !s.write || p == nil {
		return nil, store.Bad
	}
	const q = "SELECT id,couple_id,author_id,title,content_md,media_ids_json,location_name,mood,weather,pinned,updated_at,created_at FROM plaza_posts WHERE couple_id=?"
	var author, curTitle, curBody, curMediaJSON, curLoc, curMood, curWeather string
	var curPinned int
	if e := s.t.QueryRowContext(ctx, "SELECT author_id,title,content_md,media_ids_json,location_name,mood,weather,pinned FROM plaza_posts WHERE id=? AND couple_id=?", pid, s.cid).
		Scan(&author, &curTitle, &curBody, &curMediaJSON, &curLoc, &curMood, &curWeather, &curPinned); e != nil {
		return nil, e
	}
	// Either partner may toggle pin; only author may edit content/media.
	if p.Pinned != nil && p.Title == "" && p.ContentMD == "" && p.LocationName == "" && p.Mood == "" && p.Weather == "" && len(p.MediaIDs) == 0 && p.MediaIDsJSON == "" {
		pinned := 0
		if *p.Pinned {
			pinned = 1
		}
		if e := change(ctx, s.t, "UPDATE plaza_posts SET pinned=?,updated_at=? WHERE id=? AND couple_id=?", pinned, s.now, pid, s.cid); e != nil {
			return nil, e
		}
		return list(ctx, s.t, q+" AND id=?", s.cid, pid)
	}
	if author != s.uid {
		return nil, store.Forbidden
	}
	if p.MediaIDsJSON != "" {
		if e := json.Unmarshal([]byte(p.MediaIDsJSON), &p.MediaIDs); e != nil {
			return nil, store.Bad
		}
	}
	if p.MediaIDs == nil {
		p.MediaIDs = []string{}
	}
	if len(p.MediaIDs) > 20 || p.ContentMD == "" && p.Title == "" && len(p.MediaIDs) == 0 {
		return nil, store.Bad
	}
	for _, mid := range p.MediaIDs {
		if _, e := s.Media(ctx, mid); e != nil {
			return nil, e
		}
	}
	media, e := json.Marshal(p.MediaIDs)
	if e != nil {
		return nil, e
	}
	pinned := curPinned
	if p.Pinned != nil {
		if *p.Pinned {
			pinned = 1
		} else {
			pinned = 0
		}
	}
	if e = change(ctx, s.t, "UPDATE plaza_posts SET title=?,content_md=?,media_ids_json=?,location_name=?,mood=?,weather=?,pinned=?,updated_at=? WHERE id=? AND couple_id=?",
		p.Title, p.ContentMD, string(media), p.LocationName, p.Mood, p.Weather, pinned, s.now, pid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, q+" AND id=?", s.cid, pid)
}

func (s *scope) DeletePost(ctx context.Context, pid string) error {
	if !s.write {
		return store.Forbidden
	}
	var author string
	if e := s.t.QueryRowContext(ctx, "SELECT author_id FROM plaza_posts WHERE id=? AND couple_id=?", pid, s.cid).Scan(&author); e != nil {
		return e
	}
	if author != s.uid {
		return store.Forbidden
	}
	if e := exec(ctx, s.t, "DELETE FROM plaza_reactions WHERE post_id=?", pid); e != nil {
		return e
	}
	return change(ctx, s.t, "DELETE FROM plaza_posts WHERE id=? AND couple_id=?", pid, s.cid)
}

// Reactions verifies the root and parent before recursively traversing only this post.
func (s *scope) Reactions(ctx context.Context, pid string, r *store.Reaction) (store.Rows, error) {
	var ok int
	if e := s.t.QueryRowContext(ctx, "SELECT 1 FROM plaza_posts WHERE id=? AND couple_id=?", pid, s.cid).Scan(&ok); e != nil {
		return nil, e
	}
	if r != nil {
		if !s.write {
			return nil, store.Forbidden
		}
		if !(r.ReactionType == "emoji" && r.Emoji != "" || r.ReactionType == "reply" && r.Content != "") {
			return nil, store.Bad
		}
		if r.ReactionType == "emoji" {
			var existing string
			err := s.t.QueryRowContext(ctx, `SELECT id FROM plaza_reactions WHERE post_id=? AND coalesce(parent_id,'')=? AND author_id=? AND reaction_type='emoji' AND emoji=?`, pid, r.ParentID, s.uid, r.Emoji).Scan(&existing)
			if err == nil && existing != "" {
				if e := change(ctx, s.t, "DELETE FROM plaza_reactions WHERE id=?", existing); e != nil {
					return nil, e
				}
				var parent any
				if r.ParentID != "" {
					parent = r.ParentID
				}
				return store.Rows{{
					"id": existing, "post_id": pid, "parent_id": parent,
					"author_id": s.uid, "reaction_type": "emoji", "emoji": r.Emoji,
					"content": "", "created_at": s.now, "deleted": true,
				}}, nil
			}
			if err != nil && !errors.Is(err, sql.ErrNoRows) {
				return nil, err
			}
		}
		rid := id()
		e := change(ctx, s.t, `INSERT INTO plaza_reactions SELECT ?,?,nullif(?,''),?,?,?,?,? WHERE ?='' OR EXISTS(SELECT 1 FROM plaza_reactions WHERE post_id=? AND id=?)`, rid, pid, r.ParentID, s.uid, r.ReactionType, r.Emoji, r.Content, s.now, r.ParentID, pid, r.ParentID)
		if e != nil {
			return nil, e
		}
		return list(ctx, s.t, "SELECT id,post_id,parent_id,author_id,reaction_type,emoji,content,created_at FROM plaza_reactions WHERE id=?", rid)
	}
	return list(ctx, s.t, `WITH RECURSIVE tree(id,depth,path) AS (
 SELECT id,0,printf('%020d',rowid) FROM plaza_reactions WHERE post_id=? AND parent_id IS NULL
 UNION ALL SELECT c.id,t.depth+1,t.path||'/'||printf('%020d',c.rowid)
 FROM tree t JOIN plaza_reactions c ON c.parent_id=t.id WHERE c.post_id=?
 ) SELECT r.id,post_id,parent_id,author_id,reaction_type,emoji,content,created_at,depth FROM tree JOIN plaza_reactions r ON tree.id=r.id ORDER BY path`, pid, pid)
}

// Presence strips precise coordinates before storage and event publication in privacy mode.
func (s *scope) Presence(ctx context.Context, p *store.Presence) (store.Row, error) {
	const q = "SELECT user_id,couple_id,latitude,longitude,location_accuracy,city,fuzzy_distance_only,battery_pct,is_charging,dnd_enabled,weather_summary,temp_c,geofence_label,goodnight_at,updated_at FROM partner_presence WHERE couple_id=?"
	if p == nil {
		return one(list(ctx, s.t, q+" AND user_id<>?", s.cid, s.uid))
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if p.BatteryPct < 0 || p.BatteryPct > 100 || p.Latitude != nil && (*p.Latitude < -90 || *p.Latitude > 90) || p.Longitude != nil && (*p.Longitude < -180 || *p.Longitude > 180) {
		return nil, store.Bad
	}
	if p.FuzzyDistanceOnly {
		p.Latitude = nil
		p.Longitude = nil
		p.GeofenceLabel = ""
	}
	if p.LocationAccuracy < 0 || p.LocationAccuracy > 1_000_000 {
		return nil, store.Bad
	}
	accuracy := p.LocationAccuracy
	if p.Latitude == nil || p.Longitude == nil {
		accuracy = 0
	}
	e := exec(ctx, s.t, "INSERT OR REPLACE INTO partner_presence(user_id,couple_id,latitude,longitude,location_accuracy,city,fuzzy_distance_only,battery_pct,is_charging,dnd_enabled,weather_summary,temp_c,geofence_label,goodnight_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
		s.uid, s.cid, p.Latitude, p.Longitude, accuracy, p.City, p.FuzzyDistanceOnly, p.BatteryPct, p.IsCharging, p.DndEnabled, p.WeatherSummary, p.TempC, p.GeofenceLabel, p.GoodnightAt, s.now)
	if e != nil {
		return nil, e
	}
	return one(list(ctx, s.t, q+" AND user_id=?", s.cid, s.uid))
}

// OwnPresence returns the caller's stored presence for UI refresh without exposing the partner row.
func (s *scope) OwnPresence(ctx context.Context) (store.Row, error) {
	const q = "SELECT user_id,couple_id,latitude,longitude,location_accuracy,city,fuzzy_distance_only,battery_pct,is_charging,dnd_enabled,weather_summary,temp_c,geofence_label,goodnight_at,updated_at FROM partner_presence WHERE couple_id=? AND user_id=?"
	return one(list(ctx, s.t, q, s.cid, s.uid))
}

// Entries uses a closed set of projections. Locked content never leaves SQLite.
func (s *scope) Entries(ctx context.Context, kind string, x *store.Entry) (store.Rows, error) {
	if x != nil && !s.write {
		return nil, store.Forbidden
	}
	eid := id()
	var q string
	var e error
	switch kind {
	case "focus/start", "focus/stop":
		if x == nil {
			return nil, store.Bad
		}
		e = exec(ctx, s.t, "UPDATE focus_sessions SET active=0 WHERE couple_id=? AND user_id=?", s.cid, s.uid)
		if e == nil && kind == "focus/start" {
			if x.EndsAt <= s.now {
				return nil, store.Bad
			}
			e = exec(ctx, s.t, "INSERT INTO focus_sessions VALUES(?,?,?,?,?,1,?)", eid, s.cid, s.uid, x.Title, x.EndsAt, s.now)
		}
		q = "SELECT id,user_id,title,ends_at,active,created_at FROM focus_sessions WHERE couple_id=? AND active=1 AND ends_at>?2"
		if e != nil {
			return nil, e
		}
		return list(ctx, s.t, q, s.cid, s.now)
	case "anniversaries":
		q = "SELECT id,title,calendar_type,date_str,lunar_month,lunar_day,remind_days_json,created_at FROM anniversaries WHERE couple_id=?"
		if x != nil {
			if x.Title == "" || !(x.CalendarType == "gregorian" && x.DateStr != "" || x.CalendarType == "lunar" && x.LunarMonth > 0 && x.LunarMonth <= 12 && x.LunarDay > 0 && x.LunarDay <= 30) {
				return nil, store.Bad
			}
			days, err := json.Marshal(x.RemindDays)
			if err != nil {
				return nil, err
			}
			e = exec(ctx, s.t, "INSERT INTO anniversaries VALUES(?,?,?,?,?,?,?,?,?)", eid, s.cid, x.Title, x.CalendarType, x.DateStr, x.LunarMonth, x.LunarDay, string(days), s.now)
		}
	case "ldr/capsules":
		if x != nil {
			if x.UnlockAt <= s.now || x.Content == "" {
				return nil, store.Bad
			}
			e = exec(ctx, s.t, "INSERT INTO time_capsules VALUES(?,?,?,?,?,?,?)", eid, s.cid, s.uid, x.Title, x.Content, x.UnlockAt, s.now)
			if e != nil {
				return nil, e
			}
		}
		return list(ctx, s.t, "SELECT id,author_id,title,CASE WHEN unlock_at<=? THEN content END AS content,unlock_at,created_at FROM time_capsules WHERE couple_id=?", s.now, s.cid)
	case "ldr/daily":
		q = "SELECT q.id,q.title,q.created_at,a.id AS answer_id,a.author_id,a.content FROM daily_questions q LEFT JOIN daily_answers a ON q.id=a.question_id WHERE q.couple_id=?"
		if x != nil {
			if x.QuestionID == "" {
				if x.Title == "" {
					return nil, store.Bad
				}
				e = exec(ctx, s.t, "INSERT INTO daily_questions VALUES(?,?,?,?)", eid, s.cid, x.Title, s.now)
			} else {
				e = change(ctx, s.t, "INSERT INTO daily_answers SELECT ?,couple_id,id,?,?,? FROM daily_questions WHERE couple_id=? AND id=?", eid, s.uid, x.Content, s.now, s.cid, x.QuestionID)
			}
		}
		if e != nil {
			return nil, e
		}
		rows, err := list(ctx, s.t, q, s.cid)
		if err != nil {
			return nil, err
		}
		mineAnswered := map[string]bool{}
		for _, row := range rows {
			qid, _ := row["id"].(string)
			author, _ := row["author_id"].(string)
			if qid != "" && author == s.uid {
				mineAnswered[qid] = true
			}
		}
		for _, row := range rows {
			qid, _ := row["id"].(string)
			author, _ := row["author_id"].(string)
			if author != "" && author != s.uid && !mineAnswered[qid] {
				row["content"] = ""
				row["locked"] = true
			} else {
				row["locked"] = false
			}
		}
		return rows, nil
	case "ldr/footprints":
		q = "SELECT id,author_id,title,latitude,longitude,created_at FROM footprints WHERE couple_id=?"
		if x != nil {
			e = exec(ctx, s.t, "INSERT INTO footprints VALUES(?,?,?,?,?,?,?)", eid, s.cid, s.uid, x.Title, x.Latitude, x.Longitude, s.now)
		}
	case "ldr/wishes":
		q = "SELECT id,author_id,title,done,created_at FROM wish_items WHERE couple_id=?"
		if x != nil {
			e = exec(ctx, s.t, "INSERT INTO wish_items VALUES(?,?,?,?,?,?)", eid, s.cid, s.uid, x.Title, x.Done, s.now)
		}
	case "ldr/cowatch":
		q = "SELECT id,author_id,title,url,created_at FROM cowatch_rooms WHERE couple_id=?"
		if x != nil {
			e = exec(ctx, s.t, "INSERT INTO cowatch_rooms VALUES(?,?,?,?,?,?)", eid, s.cid, s.uid, x.Title, x.URL, s.now)
		}
	default:
		return nil, store.Bad
	}
	if e != nil {
		return nil, e
	}
	return list(ctx, s.t, q, s.cid)
}

func (s *scope) UpdateWish(ctx context.Context, wid string, done bool) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if e := change(ctx, s.t, "UPDATE wish_items SET done=? WHERE id=? AND couple_id=?", done, wid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,author_id,title,done,created_at FROM wish_items WHERE couple_id=?", s.cid)
}

func (s *scope) DeleteWish(ctx context.Context, wid string) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if e := change(ctx, s.t, "DELETE FROM wish_items WHERE id=? AND couple_id=?", wid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,author_id,title,done,created_at FROM wish_items WHERE couple_id=?", s.cid)
}

func (s *scope) UpdateAnniversary(ctx context.Context, aid string, x *store.Entry) (store.Rows, error) {
	if !s.write || x == nil {
		return nil, store.Bad
	}
	if x.Title == "" || !(x.CalendarType == "gregorian" && x.DateStr != "" || x.CalendarType == "lunar" && x.LunarMonth > 0 && x.LunarMonth <= 12 && x.LunarDay > 0 && x.LunarDay <= 30) {
		return nil, store.Bad
	}
	days, err := json.Marshal(x.RemindDays)
	if err != nil {
		return nil, err
	}
	if e := change(ctx, s.t, "UPDATE anniversaries SET title=?,calendar_type=?,date_str=?,lunar_month=?,lunar_day=?,remind_days_json=? WHERE id=? AND couple_id=?",
		x.Title, x.CalendarType, x.DateStr, x.LunarMonth, x.LunarDay, string(days), aid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,title,calendar_type,date_str,lunar_month,lunar_day,remind_days_json,created_at FROM anniversaries WHERE couple_id=?", s.cid)
}

func (s *scope) DeleteAnniversary(ctx context.Context, aid string) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if e := change(ctx, s.t, "DELETE FROM anniversaries WHERE id=? AND couple_id=?", aid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,title,calendar_type,date_str,lunar_month,lunar_day,remind_days_json,created_at FROM anniversaries WHERE couple_id=?", s.cid)
}

func (s *scope) DeleteFootprint(ctx context.Context, fid string) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if e := change(ctx, s.t, "DELETE FROM footprints WHERE id=? AND couple_id=?", fid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,author_id,title,latitude,longitude,created_at FROM footprints WHERE couple_id=?", s.cid)
}

func (s *scope) Albums(ctx context.Context, a *store.Album) (store.Rows, error) {
	const q = `SELECT a.id,a.couple_id,a.name,a.description,
		coalesce(nullif(a.cover_media_id,''),(SELECT p.media_id FROM plaza_album_photos p WHERE p.album_id=a.id ORDER BY p.created_at DESC LIMIT 1),'') AS cover_media_id,
		(SELECT count(*) FROM plaza_album_photos p WHERE p.album_id=a.id) AS photo_count,
		a.created_by,a.created_at
		FROM plaza_albums a WHERE a.couple_id=?`
	if a == nil {
		return list(ctx, s.t, q+" ORDER BY a.created_at DESC", s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if a.Name == "" {
		return nil, store.Bad
	}
	if a.CoverMediaID != "" {
		if _, e := s.Media(ctx, a.CoverMediaID); e != nil {
			return nil, e
		}
	}
	aid := id()
	if e := exec(ctx, s.t, "INSERT INTO plaza_albums VALUES(?,?,?,?,?,?,?)", aid, s.cid, a.Name, a.Description, a.CoverMediaID, s.uid, s.now); e != nil {
		return nil, e
	}
	return list(ctx, s.t, q+" AND a.id=?", s.cid, aid)
}

func (s *scope) DeleteAlbum(ctx context.Context, aid string) error {
	if !s.write {
		return store.Forbidden
	}
	return change(ctx, s.t, "DELETE FROM plaza_albums WHERE id=? AND couple_id=?", aid, s.cid)
}

func (s *scope) AlbumPhotos(ctx context.Context, aid string, p *store.AlbumPhoto) (store.Rows, error) {
	var ok int
	if e := s.t.QueryRowContext(ctx, "SELECT 1 FROM plaza_albums WHERE id=? AND couple_id=?", aid, s.cid).Scan(&ok); e != nil {
		return nil, e
	}
	const q = "SELECT id,album_id,couple_id,media_id,caption,uploader_id,created_at FROM plaza_album_photos WHERE album_id=? AND couple_id=?"
	if p == nil {
		return list(ctx, s.t, q+" ORDER BY created_at DESC", aid, s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if p.MediaID == "" {
		return nil, store.Bad
	}
	if _, e := s.Media(ctx, p.MediaID); e != nil {
		return nil, e
	}
	pid := id()
	if e := exec(ctx, s.t, "INSERT INTO plaza_album_photos VALUES(?,?,?,?,?,?,?)", pid, aid, s.cid, p.MediaID, p.Caption, s.uid, s.now); e != nil {
		return nil, e
	}
	return list(ctx, s.t, q+" AND id=?", aid, s.cid, pid)
}

func (s *scope) DeleteAlbumPhoto(ctx context.Context, aid, photoID string) error {
	if !s.write {
		return store.Forbidden
	}
	return change(ctx, s.t, "DELETE FROM plaza_album_photos WHERE id=? AND album_id=? AND couple_id=?", photoID, aid, s.cid)
}

func (s *scope) Guestbook(ctx context.Context, g *store.Guestbook) (store.Rows, error) {
	const q = "SELECT id,couple_id,author_id,content,reply_content,reply_author_id,replied_at,created_at FROM plaza_guestbook WHERE couple_id=?"
	if g == nil {
		return list(ctx, s.t, q+" ORDER BY created_at DESC", s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if g.Content == "" {
		return nil, store.Bad
	}
	gid := id()
	if e := exec(ctx, s.t, "INSERT INTO plaza_guestbook VALUES(?,?,?,?,'','',0,?)", gid, s.cid, s.uid, g.Content, s.now); e != nil {
		return nil, e
	}
	return list(ctx, s.t, q+" AND id=?", s.cid, gid)
}

func (s *scope) ReplyGuestbook(ctx context.Context, gid, reply string) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if reply == "" {
		return nil, store.Bad
	}
	if e := change(ctx, s.t, "UPDATE plaza_guestbook SET reply_content=?,reply_author_id=?,replied_at=? WHERE id=? AND couple_id=?", reply, s.uid, s.now, gid, s.cid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, "SELECT id,couple_id,author_id,content,reply_content,reply_author_id,replied_at,created_at FROM plaza_guestbook WHERE couple_id=? AND id=?", s.cid, gid)
}

func (s *scope) DeleteGuestbook(ctx context.Context, gid string) error {
	if !s.write {
		return store.Forbidden
	}
	return change(ctx, s.t, "DELETE FROM plaza_guestbook WHERE id=? AND couple_id=?", gid, s.cid)
}
