package httpapi

import (
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/geocode"
	"context"
	"encoding/json"
	"github.com/google/uuid"
	"strings"
	"testing"
	"time"
)

type fakeLocator struct{ city string }

func (f fakeLocator) City(ctx context.Context, _ config.Settings, _, _ float64, authorize geocode.BeforeProvider) (string, error) {
	return f.city, authorize(ctx)
}

func TestPresenceGeocodesCityAndReportsSources(t *testing.T) {
	s := setup(t)
	s.api.Geo = fakeLocator{city: "上海"}
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	s.request("PUT", "/presence", a, obj{
		"latitude": 31.23, "longitude": 121.47, "location_accuracy": 35, "city": "伪造",
		"weather_summary": "小雨", "temp_c": 15,
	}, 200)
	legacy := s.requestVersion("GET", "/presence/partner", b, nil, 200, "2")
	if legacy["city"] != "" || legacy["latitude"] != nil || legacy["weather_summary"] != "" || legacy["location_mode"] != "off" {
		t.Fatal("legacy upload disclosed location without consent")
	}
	cid := s.request("GET", "/location/share", a, nil, 200)["couple_id"]
	share := s.request("PUT", "/location/share", a, obj{"couple_id": cid, "mode": "precise"}, 200)
	s.request("PUT", "/location/fix", a, obj{
		"couple_id": cid, "revision": share["revision"], "sampled_at": time.Now().Unix(),
		"latitude": 31.23, "longitude": 121.47, "location_accuracy": 35,
		"weather_summary": "小雨", "temp_c": 15,
	}, 200)
	me := s.requestVersion("GET", "/presence/me", a, nil, 200, "2")
	if me["city"] != "上海" || me["location_accuracy"] != float64(35) || me["weather_summary"] != "小雨" {
		t.Fatalf("own presence = %v", me)
	}
	partner := s.requestVersion("GET", "/presence/partner", b, nil, 200, "2")
	if partner["city"] != "上海" || partner["latitude"] != float64(31.23) {
		t.Fatalf("partner presence = %v", partner)
	}
	sources := s.request("GET", "/meta/sources", a, nil, 200)
	if sources["city_source"] != "openstreetmap" || sources["weather_source"] != "open-meteo" {
		t.Fatalf("sources = %v", sources)
	}
}

func TestQuestionQuoteFreezesBothAnswersAndUnlocksOnlyAfterBothAnswer(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	s.request("POST", "/ldr/daily", a, obj{"title": "今天最想对对方说什么？"}, 200)
	qid := s.request("GET", "/ldr/daily", a, nil, 200)["rows"].([]any)[0].(map[string]any)["id"].(string)
	s.request("POST", "/ldr/daily", b, obj{"question_id": qid, "content": "想你了"}, 200)
	key, e := uuid.NewV7()
	check(t, e)
	msg := obj{
		"client_msg_id": key.String(), "msg_type": "quote", "content_md": "我也想你",
		"quote_question_id": qid, "quote_question_title": "伪造标题", "quote_question_answers_json": "[]",
	}
	// 只有一方回答时不得引用，避免泄露未解锁答案。
	s.request("POST", "/chat/messages", a, msg, 400)
	s.request("POST", "/ldr/daily", a, obj{"question_id": qid, "content": "一直想你"}, 200)
	sent := s.request("POST", "/chat/messages", b, msg, 200)
	if sent["quote_question_title"] != "今天最想对对方说什么？" {
		t.Fatalf("title was not server snapshot: %v", sent)
	}
	answers := sent["quote_question_answers_json"].(string)
	var rows []map[string]string
	check(t, json.Unmarshal([]byte(answers), &rows))
	if len(rows) != 2 || !strings.Contains(answers, "想你了") || !strings.Contains(answers, "一直想你") {
		t.Fatalf("answers snapshot = %s", answers)
	}
	s.request("POST", "/chat/messages/"+sent["id"].(string)+"/recall", b, nil, 200)
	hist := s.request("GET", "/chat/messages?after_seq=0", a, nil, 200)["rows"].([]any)
	for _, raw := range hist {
		row := raw.(map[string]any)
		if row["id"] == sent["id"] && (row["quote_question_id"] != nil || row["quote_question_title"] != nil ||
			row["quote_question_answers_json"] != nil) {
			t.Fatalf("recall did not clear snapshot: %v", row)
		}
	}
}

func TestPlazaQuoteFreezesSnapshotEvenAfterPostEditAndRecall(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	media := s.request("POST", "/media/upload", a, []byte("\x89PNG\r\n\x1a\nhello"), 200)
	mid := media["id"].(string)
	post := s.request("POST", "/plaza/posts", a, obj{
		"title": "周末计划", "content_md": "# 标题\n**一起**去看海！", "media_ids": []string{mid},
	}, 200)
	pid := post["id"].(string)
	key, e := uuid.NewV7()
	check(t, e)
	msg := obj{
		"client_msg_id": key.String(), "msg_type": "quote", "content_md": "好呀，一起",
		"quote_post_id": pid, "quote_post_title": "伪造标题", "quote_post_excerpt": "伪造摘要",
		"quote_post_media_id": "fake",
	}
	sent := s.request("POST", "/chat/messages", b, msg, 200)
	if sent["quote_post_title"] != "周末计划" || sent["quote_post_excerpt"] != "标题 一起去看海！" ||
		sent["quote_post_media_id"] != mid || sent["quote_post_author_id"] == "" {
		t.Fatalf("post snapshot = %v", sent)
	}
	edited := s.request("PUT", "/plaza/posts/"+pid, a, obj{"title": "改后标题", "content_md": "改后正文"}, 200)
	if edited["title"] != "改后标题" {
		t.Fatal("post edit failed")
	}
	hist := s.request("GET", "/chat/messages?after_seq=0", a, nil, 200)["rows"].([]any)
	var kept map[string]any
	for _, raw := range hist {
		row := raw.(map[string]any)
		if row["id"] == sent["id"] {
			kept = row
		}
	}
	if kept == nil || kept["quote_post_title"] != "周末计划" || kept["quote_post_excerpt"] != "标题 一起去看海！" ||
		kept["quote_post_media_id"] != mid {
		t.Fatalf("historical quote changed after edit: %v", kept)
	}
	s.request("POST", "/chat/messages/"+sent["id"].(string)+"/recall", b, nil, 200)
	hist = s.request("GET", "/chat/messages?after_seq=0", a, nil, 200)["rows"].([]any)
	for _, raw := range hist {
		row := raw.(map[string]any)
		if row["id"] == sent["id"] && (row["quote_post_id"] != nil || row["quote_post_title"] != nil ||
			row["quote_post_excerpt"] != nil || row["quote_post_media_id"] != nil) {
			t.Fatalf("recall did not clear post snapshot: %v", row)
		}
	}
	s.request("DELETE", "/plaza/posts/"+pid, a, nil, 200)
	key2, e := uuid.NewV7()
	check(t, e)
	s.request("POST", "/chat/messages", a, obj{
		"client_msg_id": key2.String(), "msg_type": "quote", "content_md": "还能引用吗",
		"quote_post_id": pid,
	}, 400)
}

func TestTransactionQuoteSupportsAllKindsAndSurvivesDeletion(t *testing.T) {
	s := setup(t)
	a, b := token(s.login("a")), token(s.login("b"))
	s.pair(a, b)
	acc := s.request("POST", "/finance/accounts", a, obj{"name": "零花钱", "pool_type": "personal", "balance_cents": 10000}, 200)
	aid := acc["id"].(string)
	target := s.request("POST", "/finance/accounts", a, obj{"name": "储蓄", "pool_type": "personal", "balance_cents": 0}, 200)
	toID := target["id"].(string)
	media := s.request("POST", "/media/upload", a, []byte("\x89PNG\r\n\x1a\nhello"), 200)
	mid := media["id"].(string)
	occurred := int64(1797385000)
	expense := s.request("POST", "/finance/transactions", a, obj{
		"account_id": aid, "tx_type": "expense", "amount_cents": 1234, "category": "餐饮",
		"note": "火锅", "receipt_media_id": mid, "occurred_at": occurred,
	}, 200)
	expenseID := expense["id"].(string)
	key, e := uuid.NewV7()
	check(t, e)
	sent := s.request("POST", "/chat/messages", b, obj{
		"client_msg_id": key.String(), "msg_type": "quote", "content_md": "少吃点辣",
		"quote_tx_id": expenseID, "quote_tx_type": "income", "quote_tx_category": "伪造",
		"quote_tx_amount_cents": 1, "quote_tx_currency": "USD", "quote_tx_account_name": "伪造",
		"quote_tx_note": "伪造", "quote_tx_operator_id": "fake", "quote_tx_occurred_at": 1,
	}, 200)
	if sent["quote_tx_id"] != expenseID || sent["quote_tx_type"] != "expense" ||
		sent["quote_tx_category"] != "餐饮" || sent["quote_tx_amount_cents"] != float64(1234) ||
		sent["quote_tx_currency"] != "CNY" || sent["quote_tx_account_name"] != "零花钱" ||
		sent["quote_tx_note"] != "火锅" || sent["quote_tx_receipt_media_id"] != mid ||
		sent["quote_tx_occurred_at"] != float64(occurred) || sent["quote_tx_operator_id"] == "" ||
		sent["quote_tx_operator_id"] == "fake" {
		t.Fatalf("transaction snapshot = %v", sent)
	}
	for _, txType := range []string{"income", "transfer"} {
		body := obj{"account_id": aid, "tx_type": txType, "amount_cents": 500, "category": "测试", "note": txType}
		if txType == "transfer" {
			body["to_account_id"] = toID
		}
		s.request("POST", "/finance/transactions", a, body, 200)
	}
	rows := s.request("GET", "/finance/transactions", a, nil, 200)["rows"].([]any)
	var transferID string
	for _, raw := range rows {
		row := raw.(map[string]any)
		if row["tx_type"] == "transfer" {
			transferID = row["id"].(string)
		}
	}
	if transferID == "" {
		t.Fatal("missing transfer")
	}
	key2, e := uuid.NewV7()
	check(t, e)
	transfer := s.request("POST", "/chat/messages", a, obj{
		"client_msg_id": key2.String(), "msg_type": "quote", "content_md": "存起来了",
		"quote_tx_id": transferID,
	}, 200)
	if transfer["quote_tx_type"] != "transfer" || transfer["quote_tx_to_account_name"] != "储蓄" {
		t.Fatalf("transfer snapshot = %v", transfer)
	}
	s.request("DELETE", "/finance/transactions/"+expenseID, a, nil, 200)
	key3, e := uuid.NewV7()
	check(t, e)
	s.request("POST", "/chat/messages", a, obj{
		"client_msg_id": key3.String(), "msg_type": "quote", "content_md": "已删除流水",
		"quote_tx_id": expenseID,
	}, 400)
	hist := s.request("GET", "/chat/messages?after_seq=0", b, nil, 200)["rows"].([]any)
	found := false
	for _, raw := range hist {
		row := raw.(map[string]any)
		if row["id"] == sent["id"] && row["quote_tx_id"] == expenseID && row["quote_tx_note"] == "火锅" {
			found = true
		}
	}
	if !found {
		t.Fatal("transaction quote snapshot lost after deletion")
	}
}
