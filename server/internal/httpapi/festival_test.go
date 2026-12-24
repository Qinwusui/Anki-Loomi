package httpapi

import (
	"bytes"
	"net/http"
	"testing"
)

// TestFestivalThemeEndpoints 验证公开免登录读取、管理员鉴权与参数严格校验。
func TestFestivalThemeEndpoints(t *testing.T) {
	s := setup(t)
	admin := token(s.login("admin"))
	regular := token(s.login("first"))

	// 未登录客户端可读取默认圣诞规则（12/25 ± 3 天）。
	pubBody := s.request("GET", "/theme/festival", "", nil, 200)
	rules := pubBody["festivals"].([]any)
	if len(rules) != 1 || rules[0].(map[string]any)["id"] != "christmas" || rules[0].(map[string]any)["mode"] != "auto" {
		t.Fatalf("unexpected default public festival rules: %+v", pubBody)
	}

	// 普通账号无权访问管理接口。
	s.request("GET", "/admin/festival-theme", "", nil, 401)
	s.request("GET", "/admin/festival-theme", regular, nil, 403)
	s.request("PUT", "/admin/festival-theme", regular, obj{
		"version":   1,
		"festivals": []obj{{"id": "christmas", "name": "圣诞节", "mode": "off", "month": 12, "day": 25, "days_before": 3, "days_after": 3}},
	}, 403)

	// 管理员可切换强制开启与自定义日期窗口，公开接口立即生效。
	updated := obj{
		"version": 1,
		"festivals": []obj{
			{
				"id":          "christmas",
				"name":        "圣诞节",
				"mode":        "force_on",
				"month":       12,
				"day":         25,
				"days_before": 5,
				"days_after":  4,
				"start_date":  "2026-12-20",
				"end_date":    "2026-12-30",
			},
		},
	}
	saved := s.request("PUT", "/admin/festival-theme", admin, updated, 200)
	got := saved["festivals"].([]any)[0].(map[string]any)
	if got["mode"] != "force_on" || got["start_date"] != "2026-12-20" || got["end_date"] != "2026-12-30" {
		t.Fatalf("unexpected saved festival response: %+v", saved)
	}

	pubAfter := s.request("GET", "/theme/festival", "", nil, 200)
	if pubAfter["festivals"].([]any)[0].(map[string]any)["mode"] != "force_on" {
		t.Fatalf("public endpoint did not reflect update: %+v", pubAfter)
	}

	// 非法模式、非法日期和未知字段均返回 400。
	s.request("PUT", "/admin/festival-theme", admin, obj{
		"version":   1,
		"festivals": []obj{{"id": "christmas", "name": "圣诞节", "mode": "bad", "month": 12, "day": 25, "days_before": 3, "days_after": 3}},
	}, 400)
	s.request("PUT", "/admin/festival-theme", admin, obj{
		"version":   1,
		"festivals": []obj{{"id": "christmas", "name": "圣诞节", "mode": "auto", "month": 12, "day": 25, "days_before": 3, "days_after": 3, "start_date": "2026-12-29", "end_date": "2026-12-22"}},
	}, 400)

	rawUnknown := bytes.NewBufferString(`{"version":1,"extra":true,"festivals":[{"id":"christmas","name":"圣诞节","mode":"auto","month":12,"day":25,"days_before":3,"days_after":3}]}`)
	reqUnknown, err := http.NewRequestWithContext(t.Context(), http.MethodPut, s.server.URL+"/api/v1/admin/festival-theme", rawUnknown)
	check(t, err)
	reqUnknown.Header.Set("Authorization", "Bearer "+admin)
	reqUnknown.Header.Set("Content-Type", "application/json")
	resUnknown, err := http.DefaultClient.Do(reqUnknown)
	check(t, err)
	defer resUnknown.Body.Close()
	if resUnknown.StatusCode != http.StatusBadRequest {
		t.Fatalf("unknown field PUT status = %d, want 400", resUnknown.StatusCode)
	}
}
