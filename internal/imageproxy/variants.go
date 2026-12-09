package imageproxy

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"time"

	"github.com/deepteams/webp"
	"github.com/gin-gonic/gin"
	"golang.org/x/image/draw"

	"moovie/internal/httpx"
)

// Changing the source selection, dimensions, or codec options requires a new
// variant version in both the signed reference and the mirror key.
const variantVersion = "v2"
const webpType = "image/webp"
const variantResizeWait = 200 * time.Millisecond

var variantSizes = [...]struct {
	name  string
	width int
}{{"card", 240}, {"thumb", 420}, {"hero", 600}, {"display", 780}}

func variantWidth(size string) int {
	for _, spec := range variantSizes {
		if spec.name == size {
			return spec.width
		}
	}
	return 0
}

func (r imageRef) variantSource() string {
	source, _ := r.source("display")
	return source
}

func variantKey(source, size string) string {
	return "moovie-image-" + variantVersion + ":" + size + ":" + source
}

type variantResult struct {
	data      []byte
	typ, from string
	stable    bool
}

type variantFlight struct {
	done   chan struct{}
	users  int
	budget *reservation // 由发起请求的上下文控制；最后一个使用者离开时归还
	result variantResult
	// canceled 表示发起请求在做出结果之前就断开了。等待者自己的请求还在时应重做，
	// 不能因为别人关掉页面、滑走了懒加载图片而一起返回 502。
	canceled bool
}

func (h *Handler) serveVariant(c *gin.Context, ref imageRef, size string, budget *reservation, timing *httpx.ServerTiming) {
	source := ref.variantSource()
	key := variantKey(source, size)
	wait := waitsFor(size)
	defer budget.release()
	if b := h.stagedVariant(budget, key); b != nil {
		timing.SetDesc("mirror", "pending")
		h.write(c, webpType, "memory", b)
		return
	}
	if b, typ, ok := h.readVariantBackup(budget, key, wait, timing); ok {
		h.write(c, typ, "telegram", b)
		return
	}
	budget.release()

	for h.shareVariant(budget.ctx, c, key, timing, func(b *reservation) variantResult {
		return h.makeVariant(ref, source, key, size, b, wait, timing)
	}) {
	}
}

// shareVariant 让同一规格同时只有一个请求在生成，其余请求等它的结果并各自写响应。
// 返回 true 表示发起请求中途断开、没有结果，而当前请求仍在等待，需要重新来过。
func (h *Handler) shareVariant(ctx context.Context, c *gin.Context, key string, timing *httpx.ServerTiming, produce func(*reservation) variantResult) bool {
	h.mu.Lock()
	flight, existing := h.flights[key]
	if !existing {
		flight = &variantFlight{done: make(chan struct{}), budget: &reservation{memory: h.memory, ctx: ctx}}
		if h.flights == nil {
			h.flights = make(map[string]*variantFlight)
		}
		h.flights[key] = flight
	}
	flight.users++
	h.mu.Unlock()
	defer func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		flight.users--
		if flight.users == 0 {
			flight.budget.release()
		}
	}()
	if existing {
		start := time.Now()
		select {
		case <-flight.done:
			timing.Add("image_wait", "", time.Since(start))
		case <-ctx.Done():
			return false
		}
		if flight.canceled && ctx.Err() == nil {
			return true
		}
	} else {
		func() {
			defer func() {
				// 先从表里摘掉再通知等待者：之后来的请求（包括需要重做的等待者）会开新的一轮，
				// 不会再拿到这一轮已经结束的结果。
				h.mu.Lock()
				if h.flights[key] == flight {
					delete(h.flights, key)
				}
				h.mu.Unlock()
				close(flight.done)
			}()
			result := produce(flight.budget)
			flight.budget.put(max(0, flight.budget.held-int64(len(result.data))))
			flight.result = result
			flight.canceled = len(result.data) == 0 && ctx.Err() != nil
		}()
	}
	h.writeVariant(c, flight.result)
	return false
}

func (h *Handler) writeVariant(c *gin.Context, result variantResult) {
	if len(result.data) == 0 {
		h.fail(c)
		return
	}
	if result.stable {
		h.write(c, result.typ, result.from, result.data)
		return
	}
	// A temporary response must not revalidate the immutable WebP URL.
	h.writeImage(c, result.typ, result.from, result.data)
}

func (h *Handler) makeVariant(ref imageRef, source, key, size string, budget *reservation, wait waits, timing *httpx.ServerTiming) variantResult {
	// A warm job or a previous flight can finish between the lookup and claim.
	if b := h.stagedVariant(budget, key); b != nil {
		return variantResult{b, webpType, "memory", true}
	}
	data, typ, from, err := h.readSource(budget, source, true, wait, timing)
	stable := err == nil
	if err != nil {
		// A provider may be missing the preferred rendition. The fallback can
		// be served today without committing the v2 key to those bytes.
		fallback, _ := ref.source(size)
		for i, target := range []string{ref.URL, fallback} {
			if target == source {
				continue
			}
			if i == 1 && target == ref.URL {
				break
			}
			data, typ, from, err = h.readSource(budget, target, true, wait, timing)
			if err == nil {
				break
			}
		}
	}
	if err != nil {
		return variantResult{}
	}

	// Briefly queue a cold burst. Under sustained load return the available image
	// and let the next request or the warm job produce the cacheable variant.
	start := time.Now()
	encoded, encodedType, err := h.tryResizeVariant(budget, data, size)
	timing.Add("resize", "", time.Since(start))
	if len(encoded) != 0 {
		data, typ = encoded, encodedType
	}
	stable = stable && err == nil && len(encoded) != 0 && encodedType == webpType
	if stable && h.Mirror != nil && budget.ctx.Err() == nil {
		h.Mirror.Offer(key, typ, data, ref.filename(size, typ, key))
	}
	return variantResult{data, typ, from, stable}
}

func (h *Handler) tryResizeVariant(budget *reservation, data []byte, size string) ([]byte, string, error) {
	select {
	case h.resizeSlots <- struct{}{}:
	default:
		ctx, cancel := context.WithTimeout(budget.ctx, variantResizeWait)
		defer cancel()
		if err := h.acquireResize(ctx); err != nil {
			return nil, "", err
		}
	}
	defer func() { <-h.resizeSlots }()
	img, format, err := decodeStill(data, budget)
	if err != nil || img == nil {
		return nil, "", err
	}
	return encodeVariant(img, format, data, size, budget)
}

func (h *Handler) stagedVariant(budget *reservation, key string) []byte {
	if h.Mirror != nil {
		if data := h.Mirror.staged(key); len(data) > 0 && budget.take(int64(len(data))) == nil {
			return data
		}
	}
	return nil
}

func (h *Handler) readVariantBackup(budget *reservation, key string, wait waits, timing *httpx.ServerTiming) ([]byte, string, bool) {
	data, typ, ok := h.readBackup(budget, key, wait.backup, timing)
	if ok && (typ != webpType || !isWebP(data) || animated(data)) {
		budget.put(int64(len(data)))
		return nil, "", false
	}
	return data, typ, ok
}

// Treat GIF as passthrough even when it contains only one frame. Inspect the
// containers for animation before a still decoder can discard the frames.
func animated(data []byte) bool {
	if bytes.HasPrefix(data, []byte("GIF87a")) || bytes.HasPrefix(data, []byte("GIF89a")) {
		return true
	}
	if isWebP(data) && len(data) >= 21 && string(data[12:16]) == "VP8X" {
		return data[20]&2 != 0
	}
	if bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n")) {
		for chunks := data[8:]; len(chunks) >= 12; {
			n := uint64(binary.BigEndian.Uint32(chunks)) + 12
			if n > uint64(len(chunks)) || string(chunks[4:8]) == "IDAT" {
				break
			}
			if string(chunks[4:8]) == "acTL" {
				return true
			}
			chunks = chunks[n:]
		}
	}
	return false
}

func isWebP(data []byte) bool {
	return len(data) >= 20 && string(data[:4]) == "RIFF" && string(data[8:12]) == "WEBP"
}

func decodeStill(data []byte, budget *reservation) (image.Image, string, error) {
	if animated(data) {
		return nil, "", nil
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(data))
	if errors.Is(err, image.ErrFormat) {
		return nil, "", nil
	}
	if err != nil {
		return nil, "", err
	}
	pixels := int64(cfg.Width) * int64(cfg.Height)
	if cfg.Width <= 0 || cfg.Height <= 0 || pixels > 12_000_000 {
		return nil, "", errors.New("image dimensions out of range")
	}
	bytesPerPixel := int64(4)
	if cfg.ColorModel == color.RGBA64Model || cfg.ColorModel == color.NRGBA64Model {
		bytesPerPixel = 8
	}
	if err := budget.take(pixels * bytesPerPixel); err != nil {
		return nil, "", err
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	return img, format, err
}

func encodeVariant(src image.Image, format string, data []byte, size string, budget *reservation) ([]byte, string, error) {
	w, h := src.Bounds().Dx(), src.Bounds().Dy()
	// Width is the target for both posters and stills, with a height cap
	// for unexpectedly tall sources and no upscaling for small images.
	width := variantWidth(size)
	switch {
	case h > 2*w && h > 2*width:
		w, h = max(1, w*2*width/h), 2*width
	case w > width:
		w, h = width, max(1, h*width/w)
	case format == "webp":
		return data, webpType, nil
	}
	// Includes the destination, resampler, VP8 scratch and output.
	if err := budget.take(28*int64(w)*int64(h) + 1<<20); err != nil {
		return nil, "", err
	}
	dest := image.NewRGBA(image.Rect(0, 0, w, h))
	draw.CatmullRom.Scale(dest, dest.Bounds(), src, src.Bounds(), draw.Src, nil)
	if encoded, err := encodeWebP(dest); err == nil {
		return encoded, webpType, nil
	}
	var out bytes.Buffer
	typ := "image/png"
	var err error
	if dest.Opaque() {
		typ = "image/jpeg"
		err = jpeg.Encode(&out, dest, &jpeg.Options{Quality: jpegQuality(size)})
	} else {
		err = png.Encode(&out, dest)
	}
	if err != nil {
		return nil, "", err
	}
	return out.Bytes(), typ, nil
}

func encodeWebP(img image.Image) ([]byte, error) {
	opts := webp.DefaultOptions()
	opts.Quality, opts.Method = 78, 3
	var out bytes.Buffer
	if err := webp.Encode(&out, img, opts); err != nil {
		return nil, err
	}
	if out.Len() > maxImageBytes {
		return nil, fmt.Errorf("WebP exceeds image size limit")
	}
	return out.Bytes(), nil
}
