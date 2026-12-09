package app

import (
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
