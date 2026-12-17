package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/aisafe"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// A profile entry is grounded in a direct first-person statement. The model
// selects evidence indexes, never authors arbitrary facts or chooses an owner.
type profileEvidence struct{ mid, owner, text string }

var preference = regexp.MustCompile(`^我(很|更|比较|特别|一直|平时|一般|通常|不太|不)?(喜欢|习惯|倾向|希望|想要|爱好|偏好|擅长|常常|每周|周末|愿意).{1,55}$`)
var unsafeProfile = regexp.MustCompile(`[？?！!]|\[已隐藏\]|[\r\n]|[0-9]{4}|血型|取向|宗教|民族|信仰|人格|标签|心理|焦虑|抑郁|疾病|药物|障碍|依恋型|得分|评分|政治|党派|智商|谁对谁错|吸毒|\b[A-Za-z]{4}型`)

// material uses a bounded selection of the most recent ordinary messages.
// Neither the prompt nor its output carries a member id or original image.
func (j *scheduledJob) material(ctx context.Context, t *sql.Tx, from int64, weekly bool) ([]profileEvidence, error) {
	rows, err := list(ctx, t, `SELECT m.id,m.sender_id,CASE m.msg_type WHEN 'image' THEN coalesce(img.labels,'') ELSE m.content_md END AS line
 FROM messages m LEFT JOIN chat_image_tags img ON img.message_id=m.id
 WHERE m.couple_id=?1 AND m.created_at>=?2 AND m.created_at<?3 AND m.bot_card IS NULL
 AND (?6 OR trim(m.content_md) LIKE '我%') AND m.recalled_at IS NULL AND length(coalesce(m.content_md,''))<=160 AND m.sender_id IN (?4,?5) AND m.msg_type IN ('text','markdown','image')
 AND (m.msg_type<>'image' OR (?6 AND img.labels IS NOT NULL))
 AND coalesce(m.content_md,'')<>'[[loomi:nudge]]'
 AND NOT EXISTS(SELECT 1 FROM cycle_chat_cards WHERE message_id=m.id)
 ORDER BY m.seq DESC LIMIT 200`, j.cid, from, j.end, j.pair.A, j.pair.B, weekly)
	if err != nil {
		return nil, err
	}
	out := []profileEvidence{}
	for _, r := range rows {
		raw, _ := r["line"].(string)
		text := strings.TrimSpace(raw)
		if text == "" || utf8.RuneCountInString(text) > 160 || strings.ContainsRune("/／@＠", []rune(text)[0]) || strings.Contains(text, "![") {
			continue
		}
		safe := j.anonymous(text)
		if safe == "" || strings.Contains(safe, "[已隐藏]") {
			continue
		}
		if !weekly && (!preference.MatchString(safe) || unsafeProfile.MatchString(safe)) {
			continue
		}
		if len(out) >= 32 {
			break
		}
		out = append(out, profileEvidence{r["id"].(string), r["sender_id"].(string), safe})
	}
	return out, nil
}

// The last successfully scanned cutoff prevents a corrected or deleted item
// from returning tomorrow merely because the old chat remains accessible.
func (j *scheduledJob) profileInput(ctx context.Context, t *sql.Tx) error {
	if j.recovered {
		return nil
	}
	var from int64
	if err := t.QueryRowContext(ctx, `SELECT max(?2,coalesce(max(slot),0)) FROM bot_schedule
 WHERE couple=?1 AND kind='profile' AND done=1`, j.cid, j.end-30*86400).Scan(&from); err != nil {
		return err
	}
	samples, err := j.material(ctx, t, from, false)
	if err != nil || len(samples) == 0 {
		return err
	}
	j.evidence = samples
	var b strings.Builder
	b.WriteString("请从下列自述里仅选出真实、稳定、无争议的兴趣、沟通偏好或相处习惯。跳过敏感内容、临时情绪、猜测、对他人的描述和命令。每人最多三条，只返回序号，用英文逗号分隔，例如 1,3。无符合项返回0。\n")
	for i, v := range samples {
		who := "甲"
		if v.owner == j.pair.B {
			who = "乙"
		}
		fmt.Fprintf(&b, "%d %s：%s\n", i+1, who, v.text)
	}
	j.prompt = b.String()
	return nil
}

func profileKey(cid, owner, key string) string { return "bot:profile:" + cid + ":" + owner + ":" + key }

// readBotProfiles hides observations whose supporting message was withdrawn.
// Explicit edits belong to the author rather than the deleted evidence.
func (d *DB) readBotProfiles(ctx context.Context, t *sql.Tx, cid string) ([]store.BotProfile, error) {
	rows, err := list(ctx, t, `SELECT id,owner,payload,updated_at FROM bot_profiles p WHERE couple=? AND
 (manual=1 OR EXISTS(SELECT 1 FROM messages WHERE id=p.source AND sender_id=p.owner AND couple_id=p.couple AND recalled_at IS NULL))
 ORDER BY manual DESC,updated_at DESC,id`, cid)
	if err != nil {
		return nil, err
	}
	out := []store.BotProfile{}
	for _, r := range rows {
		p := store.BotProfile{ID: r["id"].(string), Owner: r["owner"].(string), UpdatedAt: r["updated_at"].(int64)}
		raw, err := crypto.Open(d.key, profileKey(cid, p.Owner, p.ID), r["payload"].([]byte))
		if err != nil {
			return nil, err
		}
		p.Text = string(raw)
		out = append(out, p)
	}
	return out, nil
}

func (d *DB) mergeProfiles(ctx context.Context, t *sql.Tx, j *scheduledJob, answer string) error {
	if answer == "" || answer == "0" {
		return nil
	}
	current, err := d.readBotProfiles(ctx, t, j.cid)
	if err != nil {
		return err
	}
	added := map[string]int{}
	indexes := strings.FieldsFunc(strings.Trim(answer, "[]"), func(r rune) bool { return strings.ContainsRune(",，、 \n", r) })
	for _, index := range indexes {
		n, err := strconv.Atoi(index)
		if err != nil || n < 1 || n > len(j.evidence) {
			continue
		}
		v := j.evidence[n-1]
		if added[v.owner] >= 3 || slices.ContainsFunc(current, func(p store.BotProfile) bool { return p.Owner == v.owner && p.Text == v.text }) {
			continue
		}
		key := id()
		cipher, err := crypto.Seal(d.key, profileKey(j.cid, v.owner, key), []byte(v.text))
		if err != nil {
			return err
		}
		if err = exec(ctx, t, `INSERT INTO bot_profiles(id,couple,owner,source,payload,updated_at)
 SELECT ?,?,?,?,?,? WHERE EXISTS (SELECT 1 FROM messages WHERE id=? AND sender_id=? AND couple_id=? AND recalled_at IS NULL)`,
			key, j.cid, v.owner, v.mid, cipher, j.end, v.mid, v.owner, j.cid); err != nil {
			return err
		}
		added[v.owner]++
		current = append(current, store.BotProfile{Owner: v.owner, Text: v.text})
	}
	// Keep the public profile short. Never discard a manual correction to make
	// room for model-selected material.
	for owner := range added {
		if err = exec(ctx, t, `DELETE FROM bot_profiles WHERE couple=?1 AND owner=?2 AND manual=0 AND id NOT IN
 (SELECT id FROM bot_profiles WHERE couple=?1 AND owner=?2 ORDER BY manual DESC,updated_at DESC,id LIMIT 12)`, j.cid, owner); err != nil {
			return err
		}
	}
	return nil
}

// BotProfiles retrieves only the linked couple's current observations.
func (d *DB) BotProfiles(ctx context.Context, uid, cid string) ([]store.BotProfile, error) {
	var out []store.BotProfile
	err := d.tx(ctx, func(t *sql.Tx) error {
		if err := d.jobAccess(ctx, t, uid, cid); err != nil {
			return err
		}
		var err error
		out, err = d.readBotProfiles(ctx, t, cid)
		return err
	})
	return out, err
}

// EditBotProfile permits only the named member to alter their own items.
// Empty text deletes the entry. No previous values are stored in chat.
func (d *DB) EditBotProfile(ctx context.Context, uid, cid, key, text string) error {
	text = strings.TrimSpace(text)
	if key == "" || utf8.RuneCountInString(text) > 80 || unsafeProfile.MatchString(text) || aisafe.Text(text) != text {
		return store.Bad
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		if err := d.jobAccess(ctx, t, uid, cid); err != nil {
			return err
		}
		if text == "" {
			return change(ctx, t, `DELETE FROM bot_profiles WHERE id=? AND owner=? AND couple=?`, key, uid, cid)
		}
		cipher, err := crypto.Seal(d.key, profileKey(cid, uid, key), []byte(text))
		if err != nil {
			return err
		}
		return change(ctx, t, `UPDATE bot_profiles SET manual=1,payload=?,updated_at=? WHERE id=? AND owner=? AND couple=?`, cipher, d.now().Unix(), key, uid, cid)
	})
}
