package app

import (
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/media"
)

var discoverCountries = []string{"中国大陆", "中国香港", "中国台湾", "美国", "日本", "韩国", "英国", "法国", "德国", "印度", "泰国", "加拿大", "澳大利亚", "意大利", "西班牙", "俄罗斯"}

var discoverCountryAliases = map[string]string{
	"中国": "中国大陆",
	"大陆": "中国大陆",
	"香港": "中国香港",
	"台湾": "中国台湾",
}

func normalizeDiscoverCountry(raw string) string {
	country := strings.TrimSpace(raw)
	if canonical, ok := discoverCountryAliases[country]; ok {
		country = canonical
	}
	if slices.Contains(discoverCountries, country) {
		return country
	}
	return ""
}

type discoverOption struct {
	Key   string `json:"key"`
	Label string `json:"label"`
}

func discoverPeriod(filter media.Filter) discoverOption {
	switch {
	case filter.Decade > 0:
		decade := strconv.Itoa(filter.Decade)
		label := decade + "年代"
		if filter.Decade == 1980 || filter.Decade == 1990 {
			label = strconv.Itoa(filter.Decade%100) + "年代"
		}
		return discoverOption{"decade=" + decade, label}
	case filter.BeforeYear > 0:
		year := strconv.Itoa(filter.BeforeYear)
		return discoverOption{"before=" + year, year + "年前"}
	default:
		return discoverOption{"", "全部年代"}
	}
}

func discoverPeriods(filter media.Filter) []discoverOption {
	options := []discoverOption{{"", "全部年代"}}
	year := time.Now().Year()
	for d := year / 10 * 10; d >= 1980; d -= 10 {
		options = append(options, discoverPeriod(media.Filter{Decade: d}))
	}
	options = append(options, discoverPeriod(media.Filter{BeforeYear: 1980}))
	current := discoverPeriod(filter)
	for _, option := range options {
		if option.Key == current.Key {
			return options
		}
	}
	// 兼容直接访问旧版的年代链接。
	return append(options, current)
}

func discoverCountryOptions() []discoverOption {
	options := []discoverOption{{"", "全部地区"}}
	for _, country := range discoverCountries {
		options = append(options, discoverOption{country, country})
	}
	return options
}

type discoverLink struct {
	Label    string
	URL      string
	Selected bool
}

func discoverLinks(filter media.Filter, options []discoverOption, selected string, change func(*media.Filter, string)) []discoverLink {
	links := make([]discoverLink, 0, len(options))
	for _, option := range options {
		next := filter
		change(&next, option.Key)
		links = append(links, discoverLink{option.Label, discoverPageURL(next, 1, false), option.Key == selected})
	}
	return links
}

func discoverTextOptions(all string, values []string) []discoverOption {
	options := []discoverOption{{"", all}}
	for _, value := range values {
		options = append(options, discoverOption{value, value})
	}
	return options
}

func setDiscoverChoices(data gin.H, filter media.Filter, genres []string) {
	types := []discoverOption{{"", "全部"}}
	for _, mediaType := range media.Types {
		types = append(types, discoverOption{mediaType.Key, mediaType.Label})
	}
	data["TypeChoices"] = discoverLinks(filter, types, filter.Type, func(next *media.Filter, value string) {
		if next.Type != value && (next.Type == media.TypeShort || value == media.TypeShort) {
			next.Genre, next.Form, next.Country, next.Decade, next.BeforeYear = "", "", "", 0, 0
		}
		next.Type = value
	})
	genreLabel := "全部类型"
	if filter.Type == media.TypeShort {
		genreLabel = "全部题材"
		data["FormChoices"] = discoverLinks(filter, discoverTextOptions("全部剧种", media.ShortForms), filter.Form, func(next *media.Filter, value string) { next.Form = value })
	} else {
		data["CountryChoices"] = discoverLinks(filter, discoverCountryOptions(), filter.Country, func(next *media.Filter, value string) { next.Country = value })
	}
	data["GenreChoices"] = discoverLinks(filter, discoverTextOptions(genreLabel, genres), filter.Genre, func(next *media.Filter, value string) { next.Genre = value })
	data["SortChoices"] = discoverLinks(filter, []discoverOption{{"hot", "最热"}, {"rating", "高分"}, {"new", "最新"}}, filter.Sort, func(next *media.Filter, value string) { next.Sort = value })
	data["PeriodChoices"] = discoverLinks(filter, discoverPeriods(filter), discoverPeriod(filter).Key, func(next *media.Filter, value string) {
		next.Decade, next.BeforeYear = 0, 0
		key, raw, _ := strings.Cut(value, "=")
		number, _ := strconv.Atoi(raw)
		switch key {
		case "decade":
			next.Decade = number
		case "before":
			next.BeforeYear = number
		}
	})
}
