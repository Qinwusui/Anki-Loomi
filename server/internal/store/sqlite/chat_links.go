package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"strings"
	"unicode/utf8"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// sharedEntryCard stores only a reference to committed shared transactions.
// Mixed receipts never disclose personal amounts and deleted rows disappear on recheck.
func sharedEntryCard(ctx context.Context, t *sql.Tx, cid string, created int64, ids []string) (store.BotCard, error) {
	if len(ids) == 0 {
		return store.BotCard{}, store.Bad
	}
	card := store.BotCard{Bot: "zhang", Kind: "reference", Title: "记账成功", Source: "transaction", SourceID: ids[0]}
	if len(ids) > 1 {
		card.Source = "transaction_batch"
	}
	return card, markBatchEntries(ctx, t, cid, created, ids)
}

// All projections return the same columns. No client-controlled SQL, GPS coordinates,
// receipt media, hidden answers, or unreleased capsule contents may enter these cards.
var linkQueries = map[string]struct{ title, query string }{
	"album": {"双人相册", `SELECT a.id,a.name AS label,a.description||' · '||
 (SELECT count(*) FROM plaza_album_photos p WHERE p.album_id=a.id AND p.couple_id=?1)||' 张照片' AS detail,
 (SELECT media_id FROM plaza_album_photos p WHERE p.album_id=a.id AND p.couple_id=?1 ORDER BY created_at DESC LIMIT 1) AS media,
 a.created_at AS stamp FROM plaza_albums a WHERE a.couple_id=?1`},
	"photo": {"相册照片", `SELECT p.id,a.name AS label,p.caption AS detail,p.media_id AS media,p.created_at AS stamp
 FROM plaza_album_photos p JOIN plaza_albums a ON a.id=p.album_id AND a.couple_id=p.couple_id WHERE p.couple_id=?1`},
	"place": {"共同足迹", `SELECT id,title AS label,'' AS detail,'' AS media,created_at AS stamp FROM footprints WHERE couple_id=?1`},
	"wish": {"共同心愿", `SELECT id,title AS label,CASE WHEN done=1 THEN '已完成' ELSE '待实现' END AS detail,
 '' AS media,created_at AS stamp FROM wish_items WHERE couple_id=?1`},
	"guestbook": {"广场留言", `SELECT id,content AS label,reply_content AS detail,'' AS media,created_at AS stamp FROM plaza_guestbook WHERE couple_id=?1`},
	"anniversary": {"纪念日", `SELECT id,title AS label,CASE WHEN calendar_type='lunar' THEN '农历 '||lunar_month||' 月 '||lunar_day||' 日'
 ELSE date_str END AS detail,'' AS media, created_at AS stamp FROM anniversaries WHERE couple_id=?1
 UNION ALL SELECT 'love','恋爱起始日',love_start_date,'',created_at FROM couples WHERE id=?1 AND love_start_date<>''`},
	"transaction_batch": {"共同记账", `SELECT b.batch AS id,printf('共同账本 · %d 笔',count(*)) AS label,
 group_concat(a.name||' · '||coalesce(x.category,'')||' · '||CASE x.tx_type WHEN 'expense' THEN '支出' ELSE '收入' END||
 printf(' %d.%02d ',x.amount_cents/100,x.amount_cents%100)||a.currency,char(10) ORDER BY x.rowid) AS detail,'' AS media,max(x.created_at) AS stamp
 FROM bot_batch_entries b JOIN finance_transactions x ON x.id=b.tx_id JOIN finance_accounts a ON a.id=x.account_id AND a.couple_id=x.couple_id
 WHERE x.couple_id=?1 AND x.pool_type='shared' AND b.batch=?2 GROUP BY b.batch`},
	"transaction": {"账本流水", `SELECT x.id,coalesce(x.category,'')||' · '||
 CASE x.tx_type WHEN 'expense' THEN '支出' WHEN 'income' THEN '收入' ELSE '转账' END||' '||
 a.currency||' '||printf('%d.%02d',x.amount_cents/100,x.amount_cents%100) AS label,
 a.name||coalesce(' → '||b.name,'') AS detail,'' AS media,x.occurred_at AS stamp FROM finance_transactions x
 JOIN finance_accounts a ON a.id=x.account_id AND a.couple_id=x.couple_id
 LEFT JOIN finance_accounts b ON b.id=x.to_account_id AND b.couple_id=x.couple_id WHERE x.couple_id=?1`},
	"post": {"广场说说", `SELECT id,coalesce(nullif(title,''),'说说') AS label,content_md AS detail,
 CASE WHEN json_valid(media_ids_json) THEN json_extract(media_ids_json,'$[0]') END AS media,created_at AS stamp
 FROM plaza_posts WHERE couple_id=?1`},
	"question": {"每日一问", `SELECT q.id,q.title AS label,group_concat(a.content,char(10)) AS detail,'' AS media,q.created_at AS stamp
 FROM daily_questions q JOIN daily_answers a ON a.question_id=q.id AND a.couple_id=q.couple_id
 WHERE q.couple_id=?1 GROUP BY q.id HAVING count(DISTINCT a.author_id)=2`},
}

// ChatLinks checks access, resolves the record and posts its link in one transaction.
func (d *DB) ChatLinks(ctx context.Context, uid string, q store.ChatLink) (store.Rows, error) {
	src, ok := linkQueries[q.Source]
	if q.Source == "transaction_batch" && (q.ID == "" || q.Request != "") {
		return nil, store.Bad
	}
	if !ok || q.Couple == "" || q.Offset < 0 || (q.ID != "" && q.Offset != 0) || utf8.RuneCountInString(q.Caption) > 500 {
		return nil, store.Bad
	}
	if q.Request != "" {
		k, err := uuid.Parse(q.Request)
		if err != nil || k.String() != q.Request || q.ID == "" {
			return nil, store.Bad
		}
	}
	var rows store.Rows
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		if p.ID != q.Couple {
			return store.Forbidden
		}
		rows, err = list(ctx, t, `SELECT id,coalesce(label,'') AS label,coalesce(detail,'') AS detail,
 coalesce(media,'') AS media,coalesce(stamp,0) AS stamp FROM (`+src.query+`)
 WHERE (?2='' OR id=?2) ORDER BY stamp DESC,id DESC LIMIT 30 OFFSET ?3`, p.ID, q.ID, q.Offset)
		if err != nil || q.Request == "" {
			return err
		}
		if len(rows) != 1 {
			return store.Missing
		}
		card := store.BotCard{
			Bot: "ji", Kind: "reference", Title: src.title, Source: q.Source, SourceID: q.ID, Body: strings.TrimSpace(q.Caption),
		}
		row, err := d.SendBotCard(ctx, t, uid, p.ID, "reference:"+uid+":"+q.Request, card)
		if err != nil {
			return err
		}
		// A retry can only acknowledge the original selection and caption, never a recalled link.
		var stored store.BotCard
		raw, ok := row["bot_card"].(string)
		if !ok || json.Unmarshal([]byte(raw), &stored) != nil || stored.Source != card.Source || stored.SourceID != card.SourceID || stored.Body != card.Body {
			return store.Conflict
		}
		return nil
	})
	return rows, err
}
