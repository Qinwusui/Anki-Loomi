package sqlite

import (
	"strings"
	"testing"
)

func TestMarkdownExcerpt(t *testing.T) {
	cases := map[string]string{
		"# 周末\n\n**一起**去看海 [攻略](https://example.org)\n![图](loomi://media/pic-1)\n---\n> 记得带伞": "周末 一起去看海 攻略 记得带伞",
		"普通文本，**保留**标点。": "普通文本，保留标点。",
	}
	for input, want := range cases {
		if got := markdownExcerpt(input, quoteExcerptRunes); got != want {
			t.Fatalf("excerpt(%q) = %q, want %q", input, got, want)
		}
	}
	input := strings.Repeat("字", quoteExcerptRunes+1)
	want := strings.Repeat("字", quoteExcerptRunes) + "…"
	if got := markdownExcerpt(input, quoteExcerptRunes); got != want {
		t.Fatalf("truncation mismatch: %q", got)
	}
	if got := markdownExcerpt("   ", quoteExcerptRunes); got != "" {
		t.Fatalf("blank excerpt = %q", got)
	}
}

func TestFirstPostMediaID(t *testing.T) {
	if got := firstPostMediaID(`["grid-1","grid-2"]`, "![图](loomi://media/inline-1)"); got != "grid-1" {
		t.Fatalf("grid media = %q", got)
	}
	if got := firstPostMediaID("", "![图](loomi://media/inline-1)"); got != "inline-1" {
		t.Fatalf("inline media = %q", got)
	}
	if got := firstPostMediaID("[]", "no media"); got != "" {
		t.Fatalf("empty media = %q", got)
	}
}
