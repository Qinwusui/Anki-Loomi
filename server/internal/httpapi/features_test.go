package httpapi

import (
	"com.anki.loomi/server/internal/config"
	"context"
	"encoding/json"
	"github.com/google/uuid"
	"strings"
	"testing"
)

type fakeLocator struct{ city string }

func (f fakeLocator) City(context.Context, config.Settings, float64, float64) (string, error) {
	return f.city, nil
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
	me := s.request("GET", "/presence/me", a, nil, 200)
	if me["city"] != "上海" || me["location_accuracy"] != float64(35) || me["weather_summary"] != "小雨" {
		t.Fatalf("own presence = %v", me)
	}
	partner := s.request("GET", "/presence/partner", b, nil, 200)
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
