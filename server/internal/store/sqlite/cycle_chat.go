package sqlite

import (
	"context"
	"crypto/hmac"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"slices"
	"strings"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// sealedCard 只保存发送时选中的内容，绝不持久化原始日历、备注、授权或令牌。
type sealedCard struct {
	PreviewDigest string // 幂等校验随密文一并撤回，已用摘要表无法关联原消息。
	Selection     store.CycleCardSelection
	Card          store.CycleCard
}

// cardPair 在读写事务内验证当前关系和已完成的个人资料，冷静期同样不可读。
func (d *DB) cardPair(ctx context.Context, t *sql.Tx, uid, cid string) (store.Pair, error) {
	p, err := d.activeCyclePair(ctx, t, uid)
	if err != nil {
		return store.Pair{}, err
	}
	if cid == "" || p.ID != cid || p.PartnerID == "" {
		return store.Pair{}, store.Forbidden
	}
	var gender store.Gender
	if err = t.QueryRowContext(ctx, "SELECT gender FROM users WHERE id=?", uid).Scan(&gender); err != nil {
		return store.Pair{}, fmt.Errorf("check card viewer: %w", err)
	}
	if !gender.Valid() {
		return store.Pair{}, store.Forbidden
	}
	return p, nil
}

// prepareCard 为当前用户重算完整预览，并绑定选择、授权和实际显示值。
// 不用全书版本做签名，避免通过试发探测对方未共享的记录变动。
func (d *DB) prepareCard(ctx context.Context, t *sql.Tx, uid string, p store.Pair, s store.CycleCardSelection, nonce string) (store.PendingCycleCard, error) {
	var pending store.PendingCycleCard
	own := s.OwnerID == uid
	if !own && s.OwnerID != p.PartnerID {
		return pending, store.Forbidden
	}
	book, err := d.readCycle(ctx, t, s.OwnerID, p, !own)
	if err != nil {
		return pending, err
	}
	if !own && !book.Sharing {
		return pending, store.Forbidden
	}
	card := book.CardSource(d.now(), own, s.OffsetMinutes).Select(s)
	if len(card.Items) != len(s.Fields) {
		return pending, store.Conflict
	}
	var grant *store.CycleScope
	if !own {
		grant = book.EffectiveScope()
	}
	payload, err := json.Marshal(struct {
		User, Nonce string
		Selection   store.CycleCardSelection
		Card        store.CycleCard
		Grant       *store.CycleScope
	}{uid, nonce, s, card, grant})
	if err != nil {
		return pending, fmt.Errorf("encode preview: %w", err)
	}
	token := nonce + "." + crypto.Digest(d.key, "cycle.chat.preview", string(payload))
	return store.PendingCycleCard{Selection: s, Card: card, Token: token}, nil
}

// PreviewCycleCard 仅返回在线预览，不产生消息或授权变更。
func (d *DB) PreviewCycleCard(ctx context.Context, uid string, s store.CycleCardSelection) (store.PendingCycleCard, error) {
	var pending store.PendingCycleCard
	err := d.tx(ctx, func(t *sql.Tx) error {
		if err := s.Validate(uid, d.now()); err != nil {
			return err
		}
		p, err := d.cardPair(ctx, t, uid, s.CoupleID)
		if err != nil {
			return err
		}
		pending, err = d.prepareCard(ctx, t, uid, p, s, crypto.Opaque())
		return err
	})
	if err != nil {
		return store.PendingCycleCard{}, err
	}
	return pending, nil
}

// cardAAD 把密文限定到原始关系、发送者与消息，阻止跨消息替换。
func cardAAD(cid, sender, mid string) string {
	return "cycle.chat:" + cid + ":" + sender + ":" + mid
}

// openCard 校验密文与实际消息归属。异常时不得展示任何详情。
func (d *DB) openCard(cid, sender, mid string, cipher []byte) (sealedCard, error) {
	var saved sealedCard
	raw, err := crypto.Open(d.key, cardAAD(cid, sender, mid), cipher)
	if err != nil {
		return saved, fmt.Errorf("open card: %w", err)
	}
	if err = json.Unmarshal(raw, &saved); err != nil {
		return saved, fmt.Errorf("decode card: %w", err)
	}
	return saved, nil
}

// SendCycleCard 在同一事务内处理幂等、重新授权和消息入库。
// 仅新消息返回非空关系供提交后广播，重试永不返回健康详情。
func (d *DB) SendCycleCard(ctx context.Context, uid string, in store.CycleCardSend) (store.Row, store.Pair, error) {
	key, err := uuid.Parse(in.ClientMsgID)
	if err != nil || key.Version() != 7 || key.Variant() != uuid.RFC4122 || key.String() != in.ClientMsgID {
		return nil, store.Pair{}, store.Bad
	}
	nonce, _, ok := strings.Cut(in.Token, ".")
	if !ok || nonce == "" {
		return nil, store.Pair{}, store.Conflict
	}
	content := "[日历卡片]"
	if in.ContentMD != "" {
		content += "\n" + in.ContentMD
	}
	digest := crypto.Digest(d.key, "cycle.chat.consumed", in.Token)
	s := in.Selection
	var row store.Row
	var notify store.Pair
	err = d.tx(ctx, func(t *sql.Tx) error {
		if err := s.Validate(uid, d.now()); err != nil {
			return err
		}
		p, err := d.cardPair(ctx, t, uid, s.CoupleID)
		if err != nil {
			return err
		}
		old, err := one(list(ctx, t, messages+" AND client_msg_id=?", p.ID, in.ClientMsgID))
		if err == nil {
			if old["sender_id"] != uid || old["content_md"] != content || old["cycle_card"] != int64(1) {
				return store.Conflict
			}
			// 仅接受完全一致的请求，不能将普通消息、不同附言或其他预览当作已发送。
			var cipher []byte
			mid := old["id"].(string)
			err = t.QueryRowContext(ctx, `SELECT card_cipher FROM cycle_chat_cards WHERE message_id=?`, mid).Scan(&cipher)
			if errors.Is(err, sql.ErrNoRows) {
				return store.Conflict
			}
			if err != nil {
				return fmt.Errorf("read previous send: %w", err)
			}
			saved, err := d.openCard(p.ID, uid, mid, cipher)
			if err != nil {
				return err
			}
			if !hmac.Equal([]byte(saved.PreviewDigest), []byte(digest)) || !reflect.DeepEqual(saved.Selection, s) {
				return store.Conflict
			}
			row = old
			return nil
		}
		if !errors.Is(err, store.Missing) {
			return err
		}
		pending, err := d.prepareCard(ctx, t, uid, p, s, nonce)
		if err != nil {
			return err
		}
		if !hmac.Equal([]byte(in.Token), []byte(pending.Token)) {
			return store.Conflict
		}
		mid := id()
		raw, err := json.Marshal(sealedCard{Selection: s, Card: pending.Card, PreviewDigest: digest})
		if err != nil {
			return fmt.Errorf("encode card: %w", err)
		}
		cipher, err := crypto.Seal(d.key, cardAAD(p.ID, uid, mid), raw)
		if err != nil {
			return fmt.Errorf("encrypt card: %w", err)
		}
		if err = exec(ctx, t, `INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at)
    SELECT ?,?,?,?,coalesce(max(seq),0)+1,'quote',?,? FROM messages WHERE couple_id=?`,
			mid, p.ID, uid, in.ClientMsgID, content, d.now().Unix(), p.ID); err != nil {
			return fmt.Errorf("insert card message: %w", err)
		}
		if err = exec(ctx, t, "INSERT INTO cycle_chat_used(digest) VALUES(?)", digest); err != nil {
			return fmt.Errorf("consume preview: %w", err)
		}
		if err = exec(ctx, t, "INSERT INTO cycle_chat_cards(message_id,card_cipher) VALUES(?,?)", mid, cipher); err != nil {
			return fmt.Errorf("insert card: %w", err)
		}
		row, err = one(list(ctx, t, messages+" AND id=?", p.ID, mid))
		notify = p
		return err
	})
	if err != nil {
		return nil, store.Pair{}, err
	}
	return row, notify, nil
}

// CycleCards 一次读取最多 50 张卡片，同一所有者的授权和原始日历只读一次。
// 本人签发的快照与持续授权无关。伴侣发出的卡片双方都只能看原值仍相同的项。
func (d *DB) CycleCards(ctx context.Context, uid, cid string, ids []string) (store.CycleCardBatch, error) {
	if cid == "" || len(ids) == 0 || len(ids) > 50 {
		return store.CycleCardBatch{}, store.Bad
	}
	args := []any{cid}
	for _, mid := range ids {
		if mid == "" {
			return store.CycleCardBatch{}, store.Bad
		}
		args = append(args, mid)
	}
	batch := store.CycleCardBatch{Cards: make(map[string]store.CycleCard)}
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.cardPair(ctx, t, uid, cid)
		if err != nil {
			return err
		}
		rows, err := list(ctx, t, `SELECT id,sender_id,card_cipher FROM messages
   JOIN cycle_chat_cards ON message_id=id
   WHERE couple_id=? AND recalled_at IS NULL AND id IN (?`+strings.Repeat(",?", len(ids)-1)+")", args...)
		if err != nil {
			return fmt.Errorf("read cards: %w", err)
		}
		sources := make(map[string]store.CycleCardSource, 2)
		now := d.now()
		for _, row := range rows {
			mid, sender := row["id"].(string), row["sender_id"].(string)
			saved, err := d.openCard(cid, sender, mid, row["card_cipher"].([]byte))
			if err != nil {
				return err
			}
			card := saved.Card
			if !card.Snapshot {
				source, found := sources[card.OwnerID]
				if !found {
					book, err := d.readCycle(ctx, t, card.OwnerID, p, true)
					if err != nil {
						return err
					}
					source = book.CardSource(now, false, 0)
					sources[card.OwnerID] = source
				}
				current := source.Select(saved.Selection)
				card.Items = slices.DeleteFunc(card.Items, func(item store.CycleCardItem) bool {
					return !slices.Contains(current.Items, item)
				})
			}
			if len(card.Items) > 0 {
				batch.Cards[mid] = card
			}
		}
		return nil
	})
	if err != nil {
		return store.CycleCardBatch{}, err
	}
	return batch, nil
}
