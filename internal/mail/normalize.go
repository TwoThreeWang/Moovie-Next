package mail

import "strings"

// Normalize 把邮箱转成规范形式，用于去重、查找和频率统计。
// 1. 去首尾空白并转小写，去掉域名末尾的根域点号。
// 2. googlemail.com 归一化为 gmail.com。
// 3. 本地部分去掉 +tag 子地址（保留 + 在开头的情况，避免生成空用户名）。
// 4. 仅对 gmail.com 去掉本地部分里的点号，避免误伤其他支持点号区分账号的域名。
// 没有 @ 的输入（如 IP 地址）只做去空白转小写。
func Normalize(address string) string {
	s := strings.ToLower(strings.TrimSpace(address))
	at := strings.LastIndexByte(s, '@')
	if at <= 0 || at == len(s)-1 {
		return s
	}
	local, domain := s[:at], strings.TrimSuffix(s[at+1:], ".")
	if domain == "" {
		return s
	}
	if domain == "googlemail.com" {
		domain = "gmail.com"
	}
	if plus := strings.IndexByte(local, '+'); plus > 0 {
		local = local[:plus]
	}
	if domain == "gmail.com" {
		if stripped := strings.ReplaceAll(local, ".", ""); stripped != "" {
			local = stripped
		}
	}
	return local + "@" + domain
}
