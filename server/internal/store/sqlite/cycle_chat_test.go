package sqlite

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// TestCycleChatMigration 直接从带消息、日历与旧授权的 v8 数据库升级。
func TestCycleChatMigration(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "v8.db")
	old, err := sql.Open("sqlite", path)
	must(t, err)
	cfg := config.Config{Master: []byte(crypto.Opaque()[:32])}
	for _, migration := range []string{schema, migration002, migration003, migration004, migration005, migration006, migration007, migration008} {
		_, err = old.ExecContext(ctx, migration)
		must(t, err)
	}
	_, err = old.ExecContext(ctx, `INSERT INTO users(id,email,password_hash,gender,created_at) VALUES('a','a',?,'female',0),('b','b',?,'male',0);
 INSERT INTO couples(id,user_a_id,user_b_id,status,created_at) VALUES ('ab','a','b','active',0);
 INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at) VALUES('legacy','ab','b','client',1,'quote','[日历卡片]',1)`, crypto.Opaque(), crypto.Opaque())
	must(t, err)
	raw, err := json.Marshal(store.CycleData{Periods: []store.CyclePeriod{{Start: "2000-01-01", End: "2000-01-05"}}, Days: []store.CycleDay{}})
	must(t, err)
	book, err := crypto.Seal(cfg.Master, "cycle.book:a", raw)
	must(t, err)
	grant, err := crypto.Seal(cfg.Master, grantAAD("a", 1), []byte("ab"))
	must(t, err)
	_, err = old.ExecContext(ctx, "INSERT INTO cycle_books(owner_id,revision,book_cipher,grant_cipher) VALUES('a',1,?,?)", book, grant)
	must(t, err)
	must(t, old.Close())
	d, err := Open(ctx, path, cfg)
	must(t, err)
	t.Cleanup(func() { must(t, d.Close()) })
	must(t, d.Within(ctx, "b", false, func(g store.Group) error {
		history, err := g.Chat.History(ctx, 0)
		if err == nil && (len(history) != 1 || history[0]["cycle_card"] != int64(0) || history[0]["content_md"] != "[日历卡片]") {
			t.Fatal("legacy placeholder mistaken for real card")
		}
		return err
	}))
	selection := store.CycleCardSelection{OwnerID: "a", CoupleID: "ab", Date: "2000-01-02", Fields: []store.CycleField{store.Period}}
	pending, err := d.PreviewCycleCard(ctx, "b", selection)
	must(t, err)
	if pending.Card.Snapshot || pending.Card.Items[0].Value != "2000-01-01 至 2000-01-05" {
		t.Fatal("legacy grant changed")
	}
}

// cycleSendRequest 用真实预览和 UUIDv7 构造一次发送。
func cycleSendRequest(t *testing.T, d *DB, uid string, s store.CycleCardSelection) store.CycleCardSend {
	t.Helper()
	pending, err := d.PreviewCycleCard(t.Context(), uid, s)
	must(t, err)
	key, err := uuid.NewV7()
	must(t, err)
	return store.CycleCardSend{Selection: s, Token: pending.Token, ClientMsgID: key.String()}
}

// TestCycleChatSnapshot 验证本人发送与授权独立、密文不可移植、撤回不允许重放。
func TestCycleChatSnapshot(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.SetGender(ctx, "a", store.Female)
	must(t, err)
	note, mood := crypto.Opaque(), crypto.Opaque()[:32]
	data := store.CycleData{Periods: []store.CyclePeriod{}, Days: []store.CycleDay{{Date: "2000-01-02", Note: note, Mood: mood}}}
	_, _, err = d.SaveCycle(ctx, "a", 0, data)
	must(t, err)
	s := store.CycleCardSelection{OwnerID: "a", CoupleID: p.ID, Date: "2000-01-02", Fields: []store.CycleField{store.Mood}}
	req := cycleSendRequest(t, d, "a", s)
	if strings.Contains(req.Token, s.Date) || strings.Contains(req.Token, mood) || strings.Contains(req.Token, note) {
		t.Fatal("token disclosed data")
	}
	forged := req
	forged.Token += "x"
	if _, _, err = d.SendCycleCard(ctx, "a", forged); !errors.Is(err, store.Conflict) {
		t.Fatal("forged token accepted")
	}
	forged = req
	forged.Selection.OffsetMinutes = 1
	if _, _, err = d.SendCycleCard(ctx, "a", forged); !errors.Is(err, store.Conflict) {
		t.Fatal("selection tampering accepted")
	}
	row, notify, err := d.SendCycleCard(ctx, "a", req)
	must(t, err)
	mid := row["id"].(string)
	if notify.ID != p.ID || row["cycle_card"] != int64(1) || row["content_md"] != "[日历卡片]" || row["msg_type"] != "quote" {
		t.Fatal("incompatible envelope")
	}
	var cipher []byte
	must(t, d.db.QueryRowContext(ctx, "SELECT card_cipher FROM cycle_chat_cards WHERE message_id=?", mid).Scan(&cipher))
	if bytes.Contains(cipher, []byte(mood)) || bytes.Contains(cipher, []byte(s.Date)) {
		t.Fatal("plaintext card on disk")
	}
	raw, err := crypto.Open(d.key, cardAAD(p.ID, "a", mid), cipher)
	must(t, err)
	if bytes.Contains(raw, []byte(note)) || bytes.Contains(raw, []byte(req.Token)) || !bytes.Contains(raw, []byte(mood)) {
		t.Fatal("unexpected sensitive fields")
	}
	if _, err = d.openCard(p.ID, "a", id(), cipher); err == nil {
		t.Fatal("relocated card decrypted")
	}
	if _, err = d.CycleCards(ctx, "b", p.ID, []string{mid}); !errors.Is(err, store.Forbidden) {
		t.Fatal("incomplete profile saw health data")
	}
	_, err = d.SetGender(ctx, "b", store.Male)
	must(t, err)
	if _, err = d.PreviewCycleCard(ctx, "b", s); !errors.Is(err, store.Forbidden) {
		t.Fatal("snapshot granted partner access")
	}
	next := cycleSendRequest(t, d, "a", s)
	data.Days = []store.CycleDay{}
	_, _, err = d.SaveCycle(ctx, "a", 1, data)
	must(t, err)
	if _, _, err = d.SendCycleCard(ctx, "a", next); !errors.Is(err, store.Conflict) {
		t.Fatal("deleted source sent")
	}
	for _, viewer := range []string{"a", "b"} {
		result, err := d.CycleCards(ctx, viewer, p.ID, []string{mid, "missing", mid})
		must(t, err)
		if len(result.Cards) != 1 || !result.Cards[mid].Snapshot || result.Cards[mid].Items[0].Value != mood {
			t.Fatal("snapshot lost after deletion")
		}
	}
	replay, again, err := d.SendCycleCard(ctx, "a", req)
	must(t, err)
	if again.ID != "" || !reflect.DeepEqual(row, replay) {
		t.Fatal("retry duplicated send")
	}
	must(t, d.Within(ctx, "a", true, func(g store.Group) error { return g.Chat.Recall(ctx, mid) }))
	var count int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM cycle_chat_cards").Scan(&count))
	if count != 0 {
		t.Fatal("recalled card retained")
	}
	if _, _, err = d.SendCycleCard(ctx, "a", req); !errors.Is(err, store.Conflict) {
		t.Fatal("replayed recalled request")
	}
}

// TestCycleChatShared 校验双方逐项收回，不能回填新值、推断真实起点或借助离线缓存绕过授权。
func TestCycleChatShared(t *testing.T) {
	ctx := t.Context()
	d := fixture(t)
	now := time.Date(2024, 5, 31, 15, 59, 0, 0, time.UTC)
	d.now = func() time.Time { return now }
	p, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.SetGender(ctx, "a", store.Female)
	must(t, err)
	_, err = d.SetGender(ctx, "b", store.Female)
	must(t, err)
	date := "2024-02-29"
	data := store.CycleData{Periods: []store.CyclePeriod{{Start: "2024-02-26", End: "2024-03-02"}}, Days: []store.CycleDay{{Date: date, Note: crypto.Opaque(), Mood: "愉快", Flow: "中", Spotting: true}}}
	_, _, err = d.SaveCycle(ctx, "a", 0, data)
	must(t, err)
	grant := store.CycleScope{History: store.Last3, OffsetMinutes: 480, Fields: []store.CycleField{store.Period, store.Mood, store.Flow, store.Note}}
	_, _, err = d.ShareCycleScope(ctx, "a", p.ID, 1, grant, true)
	must(t, err)
	s := store.CycleCardSelection{OwnerID: "a", CoupleID: p.ID, Date: date, Fields: []store.CycleField{store.Period, store.Mood, store.Flow}}
	req := cycleSendRequest(t, d, "b", s)
	if _, _, err = d.SendCycleCard(ctx, "a", req); !errors.Is(err, store.Conflict) {
		t.Fatal("token crossed sender boundary")
	}
	// 仅变更授权，即使所选字段的显示值未变，也要求重新确认。
	grant.Fields = []store.CycleField{store.Period, store.Mood, store.Flow}
	_, _, err = d.ShareCycleScope(ctx, "a", p.ID, 2, grant, false)
	must(t, err)
	if _, _, err = d.SendCycleCard(ctx, "b", req); !errors.Is(err, store.Conflict) {
		t.Fatal("scope change did not invalidate preview")
	}
	req = cycleSendRequest(t, d, "b", s)
	// 未共享备注的变更对发送者不可观察。
	data.Days[0].Note = crypto.Opaque()
	_, _, err = d.SaveCycleData(ctx, "a", 3, data, true)
	must(t, err)
	req.ContentMD = "看到啦"
	row, _, err := d.SendCycleCard(ctx, "b", req)
	must(t, err)
	mid := row["id"].(string)
	if row["content_md"] != "[日历卡片]\n看到啦" {
		t.Fatal("missing legacy prefix")
	}
	verify := func(want ...store.CycleCardItem) {
		t.Helper()
		for _, uid := range []string{"a", "b"} {
			result, err := d.CycleCards(ctx, uid, p.ID, []string{mid})
			must(t, err)
			card, found := result.Cards[mid]
			if found != (len(want) > 0) || card.Snapshot || !slices.Equal(card.Items, want) {
				t.Fatal("unexpected disclosure")
			}
		}
	}
	period := store.CycleCardItem{Field: store.Period, Value: "从 2024-02-29 起可见，2024-03-02 结束"}
	flow := store.CycleCardItem{Field: store.Flow, Value: "中"}
	verify(period, store.CycleCardItem{Field: store.Mood, Value: "愉快"}, flow)
	stale := cycleSendRequest(t, d, "b", s)
	data.Days[0].Mood = "变化后"
	_, _, err = d.SaveCycleData(ctx, "a", 4, data, true)
	must(t, err)
	if _, _, err = d.SendCycleCard(ctx, "b", stale); !errors.Is(err, store.Conflict) {
		t.Fatal("changed value sent")
	}
	verify(period, flow)
	stale = cycleSendRequest(t, d, "b", s)
	grant.Fields = []store.CycleField{store.Flow, store.Mood}
	_, _, err = d.ShareCycleScope(ctx, "a", p.ID, 5, grant, false)
	must(t, err)
	if _, _, err = d.SendCycleCard(ctx, "b", stale); !errors.Is(err, store.Conflict) {
		t.Fatal("stale scope sent")
	}
	verify(flow)
	now = now.Add(time.Minute)
	verify()
	now = now.Add(-time.Minute)
	verify(flow)
	_, _, err = d.ShareCycle(ctx, "a", p.ID, 6, false)
	must(t, err)
	verify()
	if _, _, err = d.SendCycleCard(ctx, "b", stale); !errors.Is(err, store.Forbidden) {
		t.Fatal("withdrawn grant sent")
	}
	_, err = d.Pair(ctx, "a", "unbind", "")
	must(t, err)
	if _, err = d.CycleCards(ctx, "b", p.ID, []string{mid}); !errors.Is(err, store.Forbidden) {
		t.Fatal("cooling pair saw cards")
	}
}
