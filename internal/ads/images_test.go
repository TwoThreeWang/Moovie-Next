package ads_test

import (
	"bytes"
	"context"
	"image"
	"image/color"
	"image/gif"
	"image/jpeg"
	"image/png"
	"strings"
	"testing"

	"github.com/deepteams/webp"

	"moovie/internal/ads"
	"moovie/internal/db/testdb"
)

func TestUploadedImageFormats(t *testing.T) {
	store := ads.NewStore(testdb.Pool(t))
	ctx := context.Background()
	img := image.NewRGBA(image.Rect(0, 0, 12, 2))
	img.Set(1, 1, color.White)
	for _, format := range []struct {
		ext, contentType string
		encode           func(*bytes.Buffer) error
	}{
		{"jpg", "image/jpeg", func(out *bytes.Buffer) error { return jpeg.Encode(out, img, nil) }},
		{"png", "image/png", func(out *bytes.Buffer) error { return png.Encode(out, img) }},
		{"gif", "image/gif", func(out *bytes.Buffer) error { return gif.Encode(out, img, nil) }},
		{"webp", "image/webp", func(out *bytes.Buffer) error { return webp.Encode(out, img, webp.DefaultOptions()) }},
	} {
		t.Run(format.ext, func(t *testing.T) {
			var data bytes.Buffer
			if err := format.encode(&data); err != nil {
				t.Fatal(err)
			}
			item, err := store.UploadImage(ctx, "banner.txt", data.Bytes())
			if err != nil || !strings.HasSuffix(item.URL, "."+format.ext) {
				t.Fatalf("应根据实际格式保存图片: %+v %v", item, err)
			}
			got, contentType, err := store.ReadImage(ctx, item.URL)
			if err != nil || !bytes.Equal(got, data.Bytes()) || contentType != format.contentType {
				t.Fatalf("应原样读出图片: %s %v", contentType, err)
			}
		})
	}
}
