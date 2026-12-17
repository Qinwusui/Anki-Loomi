package sqlite

import (
	"context"
	"database/sql"
	"strings"

	"com.anki.loomi/server/internal/store"
)

// Labels are a closed vocabulary. Free-form captions and original OCR cannot reach scheduled AI jobs.
const imageVocabulary = " 海滩 山景 天空 日落 湖泊 海边 瀑布 森林 风景 花园 鲜花 树木 猫咪 狗狗 小鸟 宠物 美食 用餐 菜品 蛋糕 咖啡 水果 甜品 雪景 火车 飞机 建筑 旅行 电影 演唱会 生日 纪念日 "

// SaveImageTags only lets the original author label a delivered, unrevoked image in an active pair.
func (d *DB) SaveImageTags(ctx context.Context, uid, couple, client string, tags []string) error {
	if len(tags) < 1 || len(tags) > 8 || !validClient(client) {
		return store.Bad
	}
	seen := make(map[string]bool)
	for _, tag := range tags {
		if tag == "" || strings.Contains(tag, " ") || !strings.Contains(imageVocabulary, " "+tag+" ") || seen[tag] {
			return store.Bad
		}
		seen[tag] = true
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		return change(ctx, t, `INSERT INTO chat_image_tags(message_id,labels)
            SELECT m.id,? FROM messages m JOIN couples c ON c.id=m.couple_id
            WHERE m.couple_id=? AND m.sender_id=? AND m.client_msg_id=? AND m.recalled_at IS NULL
              AND c.status='active' AND (c.user_a_id=? OR c.user_b_id=?)
              AND EXISTS(SELECT 1 FROM chat_parts p WHERE p.message_id=m.id AND p.kind='image')
            ON CONFLICT(message_id) DO UPDATE SET labels=excluded.labels WHERE labels=excluded.labels`,
			strings.Join(tags, "、"), couple, uid, client, uid, uid)
	})
}
