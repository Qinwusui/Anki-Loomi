package weather

import "testing"

func TestWMOText(t *testing.T) {
	cases := map[int]string{
		0:  "晴",
		3:  "阴",
		45: "雾",
		61: "小雨",
		75: "大雪",
		82: "暴雨",
		95: "雷阵雨",
		99: "雷暴伴冰雹",
		-1: "未知天气",
	}
	for code, want := range cases {
		if got := wmoText(code); got != want {
			t.Fatalf("wmoText(%d) = %q, want %q", code, got, want)
		}
	}
}
