package imageproxy

import (
	"context"
	"image"
	"image/color"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"
	"golang.org/x/image/draw"

	"moovie/internal/httpx"
)

const coverWidth, coverHeight = 840, 400

func coverMirrorKey(key string) string { return "moovie-collection-cover:" + key }

// WarmCover stages one composite in the same upload queue as the variants.
// ready is called only after the backing file ID has been recorded.
func (h *Handler) WarmCover(ctx context.Context, key, title string, sources [4]string, ready func(context.Context) error) error {
	if h.Mirror == nil || len(key) != 64 {
		return nil
	}
	raw := coverMirrorKey(key)
	_, found, err := h.Mirror.Lookup(ctx, raw)
	if err != nil {
		return err
	}
	if found {
		if ready != nil {
			return ready(ctx)
		}
		return nil
	}
	if !h.Mirror.accepting(raw) {
		return nil
	}
	budget := &reservation{memory: h.memory, ctx: ctx}
	defer budget.release()
	if err := budget.take(28*coverWidth*coverHeight + 1<<20); err != nil {
		return err
	}
	cover := image.NewRGBA(image.Rect(0, 0, coverWidth, coverHeight))
	draw.Draw(cover, cover.Bounds(), image.NewUniform(color.RGBA{24, 24, 28, 255}), image.Point{}, draw.Src)
	for n, source := range sources {
		held := budget.held
		data, err := h.readCoverPoster(budget, source)
		if err != nil {
			return err
		}
		tile := image.Rect(n*coverWidth/4, 0, (n+1)*coverWidth/4, coverHeight)
		ok, err := h.paintPoster(cover, tile, data, budget)
		if err != nil || !ok {
			return err
		}
		budget.put(budget.held - held)
	}
	if err := h.acquireResize(ctx); err != nil {
		return err
	}
	defer func() { <-h.resizeSlots }()
	data, err := encodeWebP(cover)
	if err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	h.Mirror.offer(upload{raw: raw, contentType: webpType, data: data,
		name: cleanTitle(title) + "_片单封面_" + key[:8] + ".webp", priority: true, ready: ready})
	return nil
}

func (h *Handler) readCoverPoster(budget *reservation, source string) ([]byte, error) {
	if data := h.stagedVariant(budget, variantKey(source, "thumb")); data != nil {
		return data, nil
	}
	if data, _, ok := h.readVariantBackup(budget, variantKey(source, "thumb"), waitsFor("thumb"), nil); ok {
		return data, nil
	}
	return h.readWarmSource(budget, source)
}

func (h *Handler) paintPoster(cover *image.RGBA, tile image.Rectangle, data []byte, budget *reservation) (bool, error) {
	if err := h.acquireResize(budget.ctx); err != nil {
		return false, err
	}
	defer func() { <-h.resizeSlots }()
	src, _, err := decodeStill(data, budget)
	if err != nil || src == nil {
		return false, err
	}
	crop := src.Bounds()
	if crop.Dx()*tile.Dy() > crop.Dy()*tile.Dx() {
		width := max(1, crop.Dy()*tile.Dx()/tile.Dy())
		crop.Min.X += (crop.Dx() - width) / 2
		crop.Max.X = crop.Min.X + width
	} else {
		height := max(1, crop.Dx()*tile.Dy()/tile.Dx())
		crop.Min.Y += (crop.Dy() - height) / 2
		crop.Max.Y = crop.Min.Y + height
	}
	draw.CatmullRom.Scale(cover, tile, src, crop, draw.Over, nil)
	return true, nil
}

// ServeCover is intentionally outside /img. The caller must authorize the
// current published collection on every request, including conditional ones.
func (h *Handler) ServeCover(c *gin.Context, key string, allowed func(context.Context) bool) {
	c.Header("Cache-Control", "private, no-store")
	if h.Mirror == nil || key == "" {
		c.Status(http.StatusNotFound)
		return
	}
	if !h.requests.Allow(c.ClientIP()) {
		c.Header("Retry-After", "60")
		c.Status(http.StatusTooManyRequests)
		return
	}
	ctx, cancel := context.WithTimeout(c.Request.Context(), 6*time.Second)
	defer cancel()
	if !allowed(ctx) {
		c.Status(http.StatusNotFound)
		return
	}
	select {
	case h.slots <- struct{}{}:
		defer func() { <-h.slots }()
	case <-ctx.Done():
		c.Status(http.StatusServiceUnavailable)
		return
	}
	budget := &reservation{memory: h.memory, ctx: ctx}
	defer budget.release()
	data, typ, ok := h.readVariantBackup(budget, coverMirrorKey(key), waitsFor("thumb"), httpx.Timing(c))
	if !ok {
		c.Status(http.StatusNotFound)
		return
	}
	h.writeImage(c, typ, "telegram", data)
}
