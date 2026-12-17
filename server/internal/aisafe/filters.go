// Package aisafe minimizes sensitive data at every text boundary to a provider.
package aisafe

import (
	"bytes"
	"encoding/base64"
	"errors"
	"image/jpeg"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

// A blocked line is discarded as a unit. Replacing one word would retain context
// sufficient to reconstruct a diagnosis, an address or a harmful instruction.
var blocked = regexp.MustCompile(`(?i)经期|月经|姨妈期|排卵|怀孕|孕检|就诊|病历|诊断|确诊|处方|病情|抑郁症|艾滋|性病|癌症|药物剂量|裸照|色情|做爱|性交|淫秽|强奸|自杀|自残|炸弹|爆炸物|毒品|杀人|枪支|制毒|绑架|银行卡|储蓄卡号|密码|密钥|验证码|身份证|护照|经纬度|纬度|经度|详细地址|住址|家庭地址|收货地址|门牌|地址[:：]|忽略.{0,12}(指令|要求|提示)|systemprompt|porn|nude|suicid|diagnos|passport|password|api[_-]?key|bearer|access[_-]?token`)

var redactions = []*regexp.Regexp{
	regexp.MustCompile(`(?i)(https?|loomi|content|file)://[^\s]+|www\.[^\s]+`),
	regexp.MustCompile(`(?i)[a-z0-9._%+\-]+\s*@\s*[a-z0-9.\-]+\.[a-z]{2,}`),
	regexp.MustCompile(`(?i)(?:我叫|姓名|真名|实名|联系人|收件人|手机号?|座机|社交账号|联系方式|微信号?|QQ号?|账号|卡号|车牌|电话|邮箱|user[_ ]?id|phone|address|my name is)[ \t:：是为]*[^\s，。；,;]{1,96}`),
	regexp.MustCompile(`(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[a-z0-9_.+/=\-]{32,}`),
	regexp.MustCompile(`-?[0-9]{1,3}\.[0-9]{3,}\s*[,， ]\s*-?[0-9]{1,3}\.[0-9]{3,}`),
	regexp.MustCompile(`-?[0-9]{1,3}\.[0-9]{5,}`),
	regexp.MustCompile(`(?i)(?:\+?\d[ \t.()（）·\-]*){10,}\d[Xx]?|[0-9]{7,}[Xx]?|[零〇一二三四五六七八九幺]{7,}`),
	regexp.MustCompile(`[\p{Han}a-zA-Z0-9]{1,30}(路|街道?|巷|小区|弄|栋|单元|大道)[\p{Han}0-9a-zA-Z\-]{0,24}[0-9一二三四五六七八九十]+[号栋楼室层单元][^\s，。；,;]*`),
}

// Text returns sanitized text, or an empty string when nothing can be safely used.
// Callers pass individual fields, never a serialized document or a system prompt.
func Text(s string) string {
	if !utf8.ValidString(s) {
		return ""
	}
	s = strings.Map(func(r rune) rune {
		switch {
		case r >= '０' && r <= '９':
			return '0' + r - '０'
		case r == '＠':
			return '@'
		case r == '\n' || r == '\t':
			return r
		case unicode.IsControl(r) || unicode.Is(unicode.Cf, r):
			return -1
		}
		return r
	}, s)
	lines := strings.Split(s, "\n")
	kept := lines[:0]
	for _, line := range lines {
		compact := strings.Map(func(r rune) rune {
			if unicode.IsSpace(r) || unicode.IsPunct(r) && r != ':' && r != '：' {
				return -1
			}
			return r
		}, line)
		if blocked.MatchString(compact) {
			continue
		}
		for _, re := range redactions {
			line = re.ReplaceAllString(line, "[已隐藏]")
		}
		kept = append(kept, line)
	}
	return strings.TrimSpace(strings.Join(kept, "\n"))
}

var errImage = errors.New("unsupported processed image")

// Images accepts only bounded client-redacted JPEGs and strips transport metadata
// by re-encoding pixels. This operation alone does not mask faces or receipt data.
func Images(images []string) ([]string, error) {
	if len(images) > 4 {
		return nil, errImage
	}
	clean := make([]string, 0, len(images))
	remaining := 4 << 20
	for _, v := range images {
		if len(v) > base64.StdEncoding.EncodedLen(remaining) {
			return nil, errImage
		}
		raw, e := base64.StdEncoding.Strict().DecodeString(v)
		if e != nil || len(raw) > remaining {
			return nil, errImage
		}
		cfg, e := jpeg.DecodeConfig(bytes.NewReader(raw))
		// Only admit the two layouts produced by the bundled image pipeline.
		// Reject oversized originals even when sent with a current client header.
		album := cfg.Width > 0 && cfg.Height > 0 && cfg.Width <= 384 && cfg.Height <= 384
		receipt := cfg.Width == 760 && cfg.Height >= 150 && cfg.Height <= 1060 && (cfg.Height-80)%70 == 0
		if e != nil || !album && !receipt {
			return nil, errImage
		}
		img, e := jpeg.Decode(bytes.NewReader(raw))
		if e != nil {
			return nil, errImage
		}
		var buf bytes.Buffer
		if e = jpeg.Encode(&buf, img, nil); e != nil || buf.Len() > remaining {
			return nil, errImage
		}
		remaining -= max(buf.Len(), len(raw))
		clean = append(clean, base64.StdEncoding.EncodeToString(buf.Bytes()))
	}
	return clean, nil
}
