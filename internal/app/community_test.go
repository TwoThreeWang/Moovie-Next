package app_test

import (
	"bytes"
	"context"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/url"
	"strings"
	"testing"

	"moovie/internal/ads"
)

func TestCommunitySettingsAndPages(t *testing.T) {
	s := newSite(t)
	s.register("admin")
	admin := s.client

	s.client = s.browser()
	s.register("member")
	member := s.client

	// 非管理员不能修改交流群设置
	if r := s.form("/admin/community", url.Values{"image_url": {"https://example.com/qr.png"}}); r.status != http.StatusForbidden {
		t.Fatalf("非管理员保存交流群设置应返回 403，得到 %d", r.status)
	}

	// 管理员上传一张图片到广告素材库，用于微信群二维码
	var buf bytes.Buffer
	img := image.NewRGBA(image.Rect(0, 0, 10, 10))
	img.Set(0, 0, color.RGBA{0, 0, 0, 255})
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	uploaded, err := s.app.Ads.UploadImage(context.Background(), "wechat-qr.png", buf.Bytes())
	if err != nil {
		t.Fatal(err)
	}

	s.client = admin
	mustContain(t, s.get("/admin/ads"), "交流群设置", "微信群二维码图片链接", "TG 群链接")

	// 非法链接会被拒绝
	bad := s.form("/admin/community", url.Values{"image_url": {"javascript:alert(1)"}})
	mustContain(t, bad, "必须是 https:// 链接或本站素材库地址")

	// 合法保存
	r := s.form("/admin/community", url.Values{
		"image_url":   {uploaded.URL},
		"wechat_note": {"进群聊电影和片单"},
		"tg_url":      {"https://t.me/example_moovie"},
	})
	if r.status != http.StatusSeeOther {
		t.Fatalf("保存交流群设置应重定向，得到 %d: %s", r.status, r.body)
	}

	// 引用中的图片不能被删除
	key := strings.TrimPrefix(uploaded.URL, ads.ImagePrefix)
	if del := s.form("/admin/ads/images/"+key+"/delete", url.Values{}); del.status != http.StatusConflict {
		t.Fatalf("正在被微信群二维码引用的图片应拒绝删除，得到 %d", del.status)
	}

	// 关于页和反馈页都展示微信群弹窗与 TG 群链接
	s.client = member
	about := s.get("/about")
	mustContain(t, about, "微信群", "查看二维码", uploaded.URL, "进群聊电影和片单", "https://t.me/example_moovie")
	fb := s.get("/feedback")
	mustContain(t, fb, "加入交流群", "微信群", "TG 群", uploaded.URL, "https://t.me/example_moovie")

	// 清空微信群二维码后隐藏入口，且图片可正常删除
	s.client = admin
	s.form("/admin/community", url.Values{"image_url": {""}, "tg_url": {""}})
	aboutCleared := s.get("/about")
	if strings.Contains(aboutCleared.body, `id="wechat-group-modal"`) || strings.Contains(aboutCleared.body, "TG 群") {
		t.Fatalf("清空后关于页不应再显示微信群弹窗或 TG 群")
	}
	fbCleared := s.get("/feedback")
	if strings.Contains(fbCleared.body, "加入交流群") {
		t.Fatalf("清空后反馈页不应再显示加入交流群卡片")
	}
	if del := s.form("/admin/ads/images/"+key+"/delete", url.Values{}); del.status != http.StatusSeeOther {
		t.Fatalf("解除引用后应允许删除图片，得到 %d", del.status)
	}
}
