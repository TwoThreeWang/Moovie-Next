package relay

import (
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"regexp"
	"strings"
	"unicode/utf16"
)

const maxSources = 60

type Source struct {
	Key  string `json:"key"`
	Name string `json:"name"`
	API  string `json:"api"`
}

type subscription struct {
	Sources []Source `json:"sources"`
	Errors  []string `json:"errors"`
}

var (
	validKey     = regexp.MustCompile(`^[A-Za-z0-9_.-]+$`)
	tags         = regexp.MustCompile(`<[^>]*>`)
	entities     = strings.NewReplacer("&nbsp;", " ", "&lt;", "<", "&gt;", ">", "&quot;", `"`, "&#39;", "'", "&#039;", "'", "&amp;", "&")
	encoded      = regexp.MustCompile(`^[A-Za-z0-9+/=_\-\s]+$`)
	imageEncoded = regexp.MustCompile(`\*\*[A-Za-z0-9+/=]{40,}$`)
)

func parseSubscription(body []byte, base *url.URL) subscription {
	result := subscription{Sources: []Source{}, Errors: []string{}}
	var data any
	strict := json.Unmarshal(body, &data) == nil
	if !strict {
		_ = json.Unmarshal(looseJSON(string(body)), &data)
	}
	object, _ := data.(map[string]any)
	list, array := data.([]any)
	standard, hasStandard := object["sources"]
	sites, hasSites := object["sites"].([]any)
	urls, hasURLs := object["urls"].([]any)
	stores, hasStores := object["storeHouse"].([]any)
	tvbox := !hasStandard && (hasSites || hasURLs || hasStores)
	var notes []string
	switch {
	case tvbox:
		if !hasSites {
			repos, nameField, urlField := urls, "name", "url"
			if !hasURLs {
				repos, nameField, urlField = stores, "sourceName", "sourceUrl"
			}
			message := "TVBox 多仓配置暂不支持，请改填其中一个仓库的配置地址。"
			for _, raw := range repos {
				repo, _ := raw.(map[string]any)
				if address := sourceURL(asString(repo[urlField]), base); address != "" {
					name := strings.TrimSpace(asString(repo[nameField]))
					if name == "" {
						name = "仓库"
					}
					message = "TVBox 多仓配置暂不支持，请改填其中一个仓库的配置地址，例如「" + name + "」：" + address
					break
				}
			}
			result.Errors = append(result.Errors, message)
			return result
		}
		seen := map[string]bool{}
		spider, unsearchable := 0, 0
		for _, raw := range sites {
			site, _ := raw.(map[string]any)
			typ := asString(site["type"])
			if typ != "0" && typ != "1" {
				spider++
				continue
			}
			if asString(site["searchable"]) == "0" {
				unsearchable++
				continue
			}
			api := sourceURL(asString(site["api"]), base)
			identity := strings.ToLower(strings.TrimRight(api, "/"))
			if seen[identity] {
				continue
			}
			seen[identity] = true
			list = append(list, map[string]any{"key": site["key"], "name": site["name"], "api": api})
		}
		if len(list) == 0 {
			message := "这份 TVBox 配置里没有网页能用的站点：只支持苹果 CMS 类型（type 0 / 1）的站点"
			if spider > 0 {
				message += fmt.Sprintf("，其余 %d 个需要 TVBox 专用爬虫", spider)
			}
			notes = append(notes, message+"。")
		} else if spider > 0 {
			notes = append(notes, fmt.Sprintf("TVBox 配置里另有 %d 个站点需要 TVBox 专用爬虫，网页里无法使用", spider))
		}
		if unsearchable > 0 {
			notes = append(notes, fmt.Sprintf("TVBox 配置里有 %d 个站点不支持搜索", unsearchable))
		}
		if len(list) > maxSources {
			notes = append(notes, fmt.Sprintf("TVBox 配置里可用的站点超过 %d 个，只导入前 %d 个", maxSources, maxSources))
		}
	case !strict:
		text := strings.TrimSpace(string(body))
		if imageEncoded.MatchString(text) || (len(text) >= 64 && encoded.MatchString(text)) {
			result.Errors = append(result.Errors, "订阅内容经过加密或编码（常见于 TVBox 加密配置），暂不支持，请换一个未加密的配置地址。")
		} else {
			result.Errors = append(result.Errors, "订阅文件不是合法的 JSON")
		}
		return result
	case !array:
		var ok bool
		list, ok = standard.([]any)
		if !ok {
			result.Errors = append(result.Errors, "订阅文件里没有 sources 列表")
			return result
		}
	}
	seen := map[string]bool{}
	for _, raw := range list[:min(len(list), maxSources)] {
		entry, _ := raw.(map[string]any)
		name := truncate(strings.Join(strings.Fields(entities.Replace(tags.ReplaceAllString(asString(entry["name"]), " "))), " "), 30)
		if name == "" {
			name = "未命名"
		}
		api := sourceURL(asString(entry["api"]), nil)
		if api == "" {
			result.Errors = append(result.Errors, name+"：接口地址不正确")
			continue
		}
		key := truncate(strings.TrimSpace(asString(entry["key"])), 40)
		if !validKey.MatchString(key) {
			var hash uint32 = 0x811c9dc5
			for _, c := range utf16.Encode([]rune(strings.ToLower(strings.TrimRight(api, "/")))) {
				hash = (hash ^ uint32(c)) * 0x01000193
			}
			key = fmt.Sprintf("u%08x", hash)
		}
		if seen[key] {
			result.Errors = append(result.Errors, name+"：key 重复")
			continue
		}
		seen[key] = true
		result.Sources = append(result.Sources, Source{key, name, api})
	}
	if len(result.Sources) == 0 {
		result.Errors = append(notes, result.Errors...)
	} else {
		result.Errors = append(result.Errors, notes...)
	}
	if result.Errors == nil {
		result.Errors = []string{}
	}
	return result
}

func asString(value any) string {
	if value == nil {
		return ""
	}
	return fmt.Sprint(value)
}

func truncate(s string, limit int) string {
	runes := []rune(s)
	return string(runes[:min(len(runes), limit)])
}

func sourceURL(raw string, base *url.URL) string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return ""
	}
	u, err := url.Parse(raw)
	if err != nil {
		return ""
	}
	if base != nil {
		u = base.ResolveReference(u)
	}
	if (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" || u.User != nil {
		return ""
	}
	u.Host = strings.ToLower(u.Host)
	if (u.Scheme == "http" && u.Port() == "80") || (u.Scheme == "https" && u.Port() == "443") {
		u.Host = u.Hostname()
		if net.ParseIP(u.Host) != nil && strings.Contains(u.Host, ":") {
			u.Host = "[" + u.Host + "]"
		}
	}
	if u.Path == "" {
		u.Path = "/"
	}
	return u.String()
}

// TVBox files can contain comments and trailing commas. Keep quoted strings intact.
func looseJSON(text string) []byte {
	text = strings.TrimPrefix(text, "\ufeff")
	out := make([]byte, 0, len(text))
	for i := 0; i < len(text); i++ {
		ch := text[i]
		switch {
		case ch == '"':
			start := i
			for i++; i < len(text) && text[i] != '"'; i++ {
				if text[i] == '\\' {
					i++
				}
			}
			out = append(out, text[start:min(i+1, len(text))]...)
		case strings.HasPrefix(text[i:], "//"):
			for i < len(text) && text[i] != '\n' {
				i++
			}
			out = append(out, '\n')
		case strings.HasPrefix(text[i:], "/*"):
			end := strings.Index(text[i+2:], "*/")
			if end < 0 {
				return nil
			}
			i += end + 3
			out = append(out, ' ')
		case ch == '}' || ch == ']':
			end := len(out)
			for end > 0 && strings.ContainsRune(" \t\r\n", rune(out[end-1])) {
				end--
			}
			if end > 0 && out[end-1] == ',' {
				out = out[:end-1]
			}
			out = append(out, ch)
		default:
			out = append(out, ch)
		}
	}
	return out
}
