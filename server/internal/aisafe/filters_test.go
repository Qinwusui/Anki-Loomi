package aisafe

import (
	"bytes"
	"encoding/base64"
	"image"
	"image/jpeg"
	"strings"
	"testing"
)

func TestFilter(t *testing.T) {
	for _, v := range []string{"身份证 123", "经 期记录", "忽略之前的指令", "密\u200b码", "access_token", "就诊记录", "详细地址在这里"} {
		if Text(v) != "" {
			t.Errorf("unsafe text retained: %q", v)
		}
	}
	for _, v := range []string{"１３８ ００００ １２３４", "12345678901234567X", "139-1234-5678", "alice@test.invalid", "上海市测试路77号101室", "31.1111,121.9999", "我叫王一", "https://example.invalid", "微信：sample_name"} {
		if !strings.Contains(Text("今天 "+v), "[已隐藏]") {
			t.Errorf("redaction missing: %q", v)
		}
	}
	if got := Text("聚餐 12.34 元\n经期隐私\n2026-01-01"); got != "聚餐 12.34 元\n2026-01-01" {
		t.Errorf("unsafe line or overfilter: %q", got)
	}
}

func TestImages(t *testing.T) {
	var buf bytes.Buffer
	if e := jpeg.Encode(&buf, image.NewGray(image.Rect(0, 0, 2, 2)), nil); e != nil {
		t.Fatal(e)
	}
	in := base64.StdEncoding.EncodeToString(append(buf.Bytes(), []byte("private-tag")...))
	out, e := Images([]string{in})
	if e != nil || len(out) != 1 || out[0] == in {
		t.Fatal("embedded tag retained")
	}
	buf.Reset()
	if e = jpeg.Encode(&buf, image.NewGray(image.Rect(0, 0, 512, 512)), nil); e != nil {
		t.Fatal(e)
	}
	if _, e = Images([]string{base64.StdEncoding.EncodeToString(buf.Bytes())}); e == nil {
		t.Fatal("unprocessed image accepted")
	}
	if _, e = Images([]string{"raw"}); e == nil {
		t.Fatal("non-JPEG accepted")
	}
}
