package providers

import (
	"html"
	"strings"
	"unicode/utf8"

	nethtml "golang.org/x/net/html"
)

// PlainMetadata 检查纯文本字段。标题可能含数学符号，按实际 HTML 词法识别标签，
// 同时检查字符实体解码后的内容。数据库保留原始文字，输出时仍按上下文转义。
func PlainMetadata(value string) bool {
	if !utf8.ValidString(value) || strings.ContainsRune(value, 0) {
		return false
	}
	for range 3 {
		if strings.Contains(value, "<") {
			tokens := nethtml.NewTokenizer(strings.NewReader(value))
			for token := tokens.Next(); token != nethtml.ErrorToken; token = tokens.Next() {
				if token != nethtml.TextToken {
					return false
				}
			}
		}
		decoded := html.UnescapeString(value)
		if decoded == value {
			return true
		}
		value = decoded
	}
	return false
}

func (s *DoubanSubject) PlainMetadata() bool {
	for _, fields := range [][]string{{s.Title, s.OriginalTitle, s.Intro}, s.AKA, s.Genres, s.Countries, s.Directors, s.Actors} {
		for _, value := range fields {
			if !PlainMetadata(value) {
				return false
			}
		}
	}
	return true
}
