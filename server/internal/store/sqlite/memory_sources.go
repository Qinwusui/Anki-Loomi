package sqlite

import (
	"context"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"

	"com.anki.loomi/server/internal/store"
)

// Match the complete utterance against finite non-medical vocabularies. Never
// copy a free suffix or a second clause, even if it starts like a preference.
const foods = "(辣|辣椒|香菜|葱|洋葱|蒜|姜|芹菜|榴莲|蘑菇|茄子|苦瓜|胡萝卜|花生|牛肉|羊肉|猪肉|鸡肉|海鲜|鱼|虾|螃蟹|蛋糕|甜食|火锅|面条|米饭|苹果|草莓|芒果|西瓜|巧克力|咖啡|奶茶|可乐|牛奶|绿茶|红茶|茶|酒)"
const outings = "(看电影|看书|散步|爬山|旅行|旅游|做饭|听音乐|唱歌|拍照|画画|打球|跑步|逛街|吃饭|吃火锅|看日出|看日落|打电话|视频|见面|约会)"

var (
	memoryPreference = regexp.MustCompile("^我(很|特别|更|比较|最|不太|不)?(喜欢|偏爱|爱|偏好)(吃|喝)?(" + foods + "|" + outings + "|(红|黄|绿|蓝|白|紫|黑|粉|橙|灰)色|猫|狗|小狗|小猫|玫瑰|向日葵|郁金香|晴天|雨天|春天|冬天|秋天|夏天)$")
	memoryAvoid      = regexp.MustCompile("^我(不吃|不喝|忌口是?|不要|不喜欢吃|不爱吃|不喜欢喝)" + foods + "$")
	memoryDate       = regexp.MustCompile("^(我的?生日|我们(的)?(恋爱|结婚|相识|相遇)?纪念日)(是|在)?([0-9]{1,2})月([0-9]{1,2})[日号]$")
	memoryPromise    = regexp.MustCompile("^(我们|我)(约好|约定|说好|答应)(了)?(今天|明天|后天|每[天晚]|(这|下|每)?周[一二三四五六日天末])?(早上|中午|晚上|下午)?(一起)?(去)?" + outings + "$")
)

// memoryKind deliberately has no health path. February 29 is a valid recurring date.
func memoryKind(text string) string {
	line := strings.TrimSuffix(text, "。")
	switch {
	case memoryAvoid.MatchString(line):
		return "Avoid"
	case memoryPreference.MatchString(line):
		return "Preference"
	case memoryPromise.MatchString(line):
		return "Promise"
	}
	if m := memoryDate.FindStringSubmatch(line); m != nil {
		month, err := strconv.Atoi(m[5])
		day, e := strconv.Atoi(m[6])
		date := time.Date(2000, time.Month(month), day, 0, 0, 0, 0, time.UTC)
		if err == nil && e == nil && int(date.Month()) == month && date.Day() == day {
			return "Date"
		}
	}
	return ""
}

// Verify uses the same ACL as discovery, even after the original has left the recent window.
func (s memoryScope) suggestions(ctx context.Context, id string) ([]store.MemorySuggestion, error) {
	query := `SELECT id,created_at,content_md FROM messages m
 WHERE couple_id=? AND sender_id=? AND msg_type IN ('text','markdown')
 AND recalled_at IS NULL AND bot_card IS NULL AND bot_key IS NULL AND media_id IS NULL
 AND attachments_json IS NULL AND quote_msg_id IS NULL AND quote_question_id IS NULL
 AND quote_post_id IS NULL AND quote_tx_id IS NULL AND length(content_md) BETWEEN 1 AND 80
 AND NOT EXISTS(SELECT 1 FROM detached_replies WHERE message=m.id)
 AND NOT EXISTS(SELECT 1 FROM cycle_chat_cards WHERE message_id=m.id)`
	args := []any{s.cid, s.uid}
	if id != "" {
		query += " AND id=?"
		args = append(args, id)
	}
	rows, err := list(ctx, s.t, query+" ORDER BY seq DESC LIMIT 200", args...)
	if err != nil {
		return nil, fmt.Errorf("memory sources: %w", err)
	}
	out := []store.MemorySuggestion{}
	for _, row := range rows {
		// Legacy columns can be null. Treat incomplete source metadata as ineligible.
		source, hasID := row["id"].(string)
		at, dated := row["created_at"].(int64)
		raw, ok := row["content_md"].(string)
		if !hasID || source == "" || !dated || at <= 0 || !ok {
			continue
		}
		text := strings.TrimSpace(raw)
		if k := memoryKind(text); k != "" {
			out = append(out, store.MemorySuggestion{ID: source, At: at, Value: store.MemoryValue{Kind: k, Text: text}})
		}
	}
	if id != "" && len(out) != 1 {
		return nil, store.Conflict
	}
	return out, nil
}
