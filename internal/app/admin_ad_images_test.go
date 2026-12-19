package app_test

import (
	"bytes"
	"context"
	"image"
	"image/png"
	"mime/multipart"
	"net/http"
	"net/url"
	"strings"
	"testing"

	"moovie/internal/ads"
	"moovie/internal/media"
)

func TestAdminAdImages(t *testing.T) {
	s := newSite(t)
	s.register("evan")
	ctx := context.Background()
	var pngData bytes.Buffer
	if err := png.Encode(&pngData, image.NewRGBA(image.Rect(0, 0, 60, 10))); err != nil {
		t.Fatal(err)
	}
	postImage := func(name string, data []byte, token string) reply {
		t.Helper()
		var body bytes.Buffer
		form := multipart.NewWriter(&body)
		part, err := form.CreateFormFile("image", name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := part.Write(data); err != nil {
			t.Fatal(err)
		}
		if err := form.Close(); err != nil {
			t.Fatal(err)
		}
		return s.do(s.client, http.MethodPost, "/admin/ads/images", &body, map[string]string{
			"Content-Type": form.FormDataContentType(), "HX-Request": "true", "X-CSRF-Token": token,
		})
	}
	if r := postImage("banner.png", pngData.Bytes(), "invalid"); r.status != http.StatusForbidden {
		t.Fatalf("上传需要 CSRF: %d", r.status)
	}
	if r := postImage("fake.png", []byte("<svg xmlns='http://www.w3.org/2000/svg'/>"), s.csrf(s.client)); r.status != http.StatusBadRequest {
		t.Fatalf("应该拒绝伪装成图片的文件: %d", r.status)
	}
	if r := postImage("large.png", make([]byte, ads.MaxImageBytes+1), s.csrf(s.client)); r.status != http.StatusRequestEntityTooLarge {
		t.Fatalf("应该拒绝超过 4 MB 的文件: %d", r.status)
	}
	r := postImage("banner.png", pngData.Bytes(), s.csrf(s.client))
	if r.status != http.StatusOK {
		t.Fatalf("上传失败: %d %s", r.status, r.body)
	}
	images, err := s.app.Ads.ListImages(ctx)
	if err != nil || len(images) != 1 || !ads.IsManagedImage(images[0].URL) || images[0].Uses != 0 {
		t.Fatalf("图片元数据错误: %+v %v", images, err)
	}
	img := images[0]
	mustContain(t, r, img.URL, "banner.png", "复制链接")
	mustContain(t, s.get("/admin/ads"), "广告图片管理", "选择图片", img.URL, "admin-ads.js")
	guest := s.browser()
	direct := s.do(guest, http.MethodGet, img.URL, nil, nil)
	if direct.status != http.StatusOK || direct.body != pngData.String() || direct.header.Get("Content-Type") != "image/png" || direct.header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("本站图片地址无法使用: %d %v", direct.status, direct.header)
	}
	if r := s.do(guest, http.MethodGet, img.URL, nil, map[string]string{"If-None-Match": direct.header.Get("ETag")}); r.status != http.StatusNotModified {
		t.Fatalf("图片 ETag 应生效: %d", r.status)
	}
	if r := s.do(guest, http.MethodHead, img.URL, nil, nil); r.status != http.StatusOK || r.body != "" {
		t.Fatalf("图片 HEAD 不正确: %d", r.status)
	}
	form := url.Values{"enabled": {"on"}, "kind": {"image"}, "image_url": {img.URL}, "text": {"站内横幅"}}
	if r := s.form("/admin/ads", form); r.status != http.StatusSeeOther {
		t.Fatalf("使用已上传图片失败: %d %s", r.status, r.body)
	}
	list, err := s.app.Ads.List(ctx, ads.Sidebar)
	if err != nil || len(list) != 1 || list[0].ImageURL != img.URL {
		t.Fatalf("广告记录错误: %+v %v", list, err)
	}
	id := list[0].ID
	mediaID := s.seedMedia("12345678", "测试作品", media.TypeMovie, nil)
	for _, page := range []string{"/m/" + itoa(mediaID), "/play/" + itoa(mediaID)} {
		mustContain(t, s.get(page), "/media-img/"+itoa(id), "站内横幅")
	}
	if r := s.do(guest, http.MethodGet, "/media-img/"+itoa(id), nil, nil); r.status != http.StatusOK || r.body != pngData.String() {
		t.Fatalf("侧栏广告代理没有读取本站图片: %d", r.status)
	}
	deletePath := "/admin/ads/images/" + img.Key() + "/delete"
	if r := s.form(deletePath, url.Values{}); r.status != http.StatusConflict {
		t.Fatalf("引用中的图片不能删除: %d", r.status)
	}
	if r := s.form("/admin/ads/"+itoa(id), url.Values{"kind": {"image"}, "image_url": {s.server.URL + img.URL + "?v=1"}}); r.status != http.StatusSeeOther {
		t.Fatalf("关闭广告失败: %d", r.status)
	}
	list, err = s.app.Ads.List(ctx, ads.Sidebar)
	if err != nil || len(list) != 1 || list[0].ImageURL != img.URL {
		t.Fatalf("本站图片的绝对地址应转成相对地址: %+v %v", list, err)
	}
	if r := s.form(deletePath, url.Values{}); r.status != http.StatusConflict {
		t.Fatalf("关闭广告里的引用仍需保护: %d", r.status)
	}
	admin := s.client
	s.client = s.browser()
	s.register("viewer")
	if r := postImage("normal.png", pngData.Bytes(), s.csrf(s.client)); r.status != http.StatusForbidden {
		t.Fatalf("普通用户不能上传图片: %d", r.status)
	}
	if r := s.form(deletePath, url.Values{}); r.status != http.StatusForbidden {
		t.Fatalf("普通用户不能删除图片: %d", r.status)
	}
	s.client = admin
	if r := s.form("/admin/ads/"+itoa(id), url.Values{"kind": {"image"}}); r.status != http.StatusSeeOther {
		t.Fatalf("解除图片引用失败: %d", r.status)
	}
	if r := s.form(deletePath, url.Values{}); r.status != http.StatusSeeOther {
		t.Fatalf("删除解除引用的图片失败: %d", r.status)
	}
	if r := s.get(img.URL); r.status != http.StatusNotFound {
		t.Fatalf("已删除图片应该返回 404: %d", r.status)
	}
	if r := s.form("/admin/ads", form); r.status != http.StatusOK || !strings.Contains(r.body, "图片不存在，请重新选择图片") {
		t.Fatalf("保存已被删除的图片应该提示重新选择: %d %s", r.status, r.body)
	}
}
