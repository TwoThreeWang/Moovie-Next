package app

import (
	"io/fs"
	"regexp"
	"strings"
	"testing"
	"testing/fstest"

	"moovie/web"
)

func TestStaticAssetVersionDeterministicAndSensitive(t *testing.T) {
	v1, err := staticAssetVersion(web.Files)
	if err != nil {
		t.Fatalf("staticAssetVersion(web.Files): %v", err)
	}
	v2, err := staticAssetVersion(web.Files)
	if err != nil {
		t.Fatalf("staticAssetVersion(web.Files) 2nd: %v", err)
	}
	if len(v1) != 16 || v1 != v2 {
		t.Fatalf("version must be stable 16-hex string, got v1=%q v2=%q", v1, v2)
	}

	fsA := fstest.MapFS{
		"static/js/app.js":      {Data: []byte("console.log('a');")},
		"static/css/app.css":    {Data: []byte("body{}")},
		"templates/layout.html": {Data: []byte("<html></html>")},
	}
	fsSame := fstest.MapFS{
		"static/css/app.css":    {Data: []byte("body{}")},
		"static/js/app.js":      {Data: []byte("console.log('a');")},
		"templates/layout.html": {Data: []byte("<html changed></html>")}, // non-static file must not change hash
	}
	fsChangedBody := fstest.MapFS{
		"static/js/app.js":   {Data: []byte("console.log('b');")},
		"static/css/app.css": {Data: []byte("body{}")},
	}
	fsRenamed := fstest.MapFS{
		"static/js/app2.js":  {Data: []byte("console.log('a');")},
		"static/css/app.css": {Data: []byte("body{}")},
	}

	hA, err := staticAssetVersion(fsA)
	if err != nil {
		t.Fatal(err)
	}
	hSame, err := staticAssetVersion(fsSame)
	if err != nil {
		t.Fatal(err)
	}
	if hA != hSame {
		t.Fatalf("identical static files should yield same version: %q vs %q", hA, hSame)
	}
	hBody, err := staticAssetVersion(fsChangedBody)
	if err != nil {
		t.Fatal(err)
	}
	if hA == hBody {
		t.Fatalf("changing static file content must change version: %q", hBody)
	}
	hRenamed, err := staticAssetVersion(fsRenamed)
	if err != nil {
		t.Fatal(err)
	}
	if hA == hRenamed {
		t.Fatalf("renaming static file path must change version: %q", hRenamed)
	}
}

// 第三方库靠文件名里的版本号保证内容不变（长缓存、不跟网站版本走）。升级时要换文件名，
// 这里检查：vendor/ 下的文件名都带版本号，页面、脚本、Service Worker 里引用的都真的存在，旧地址也指向存在的文件。
func TestVendorFilesAreVersionedAndReferencesExist(t *testing.T) {
	named := regexp.MustCompile(`-\d+\.\d+\.\d+(\.min)?\.js$`)
	entries, err := fs.ReadDir(web.Files, "static/vendor")
	if err != nil || len(entries) == 0 {
		t.Fatalf("static/vendor 应该有文件: %v", err)
	}
	for _, entry := range entries {
		if !named.MatchString(entry.Name()) {
			t.Errorf("第三方库的文件名要带版本号: %s", entry.Name())
		}
	}
	reference := regexp.MustCompile(`/static/vendor/[A-Za-z0-9._-]+`)
	found := 0
	err = fs.WalkDir(web.Files, ".", func(name string, entry fs.DirEntry, err error) error {
		if err != nil || entry.IsDir() || strings.HasPrefix(name, "static/vendor/") ||
			!(strings.HasSuffix(name, ".html") || strings.HasSuffix(name, ".js")) {
			return err
		}
		body, err := fs.ReadFile(web.Files, name)
		if err != nil {
			return err
		}
		for _, path := range reference.FindAllString(string(body), -1) {
			found++
			if _, err := fs.Stat(web.Files, strings.TrimPrefix(path, "/")); err != nil {
				t.Errorf("%s 引用了不存在的 %s", name, path)
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if found == 0 {
		t.Error("页面和脚本里应该引用了第三方库")
	}
	for old, target := range vendorAliases {
		if _, err := fs.Stat(web.Files, "static/"+target); err != nil {
			t.Errorf("旧地址 %s 指向的 %s 不存在", old, target)
		}
	}
}
