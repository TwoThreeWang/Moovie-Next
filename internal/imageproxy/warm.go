package imageproxy

import (
	"context"
	"errors"
	"fmt"
	"image"
	"time"
)

const warmFetchGap = 350 * time.Millisecond

// WarmSource is shared by the batch and the request path to group renditions
// which use the same upstream picture, including different URLs for the same size family.
func WarmSource(raw, purpose string) string {
	if !Allowed(raw) || !validPurpose(purpose) {
		return ""
	}
	return (imageRef{URL: raw, Purpose: purpose}).variantSource()
}

// Warm generates only missing variants, using one source fetch and decode.
// saveColor 不为空表示调用方还要这张海报的主色：即使各规格都已经生成过，也读一次源图来取色。
// 有规格正在排队上传、或者上传队列满了时不取色，等下一轮，免得重复读源图。
func (h *Handler) Warm(ctx context.Context, raw, title, purpose string, sizes []string, saveColor func(string) error) error {
	ref := imageRef{URL: raw, Title: cleanTitle(title), Purpose: purpose}
	source := WarmSource(raw, purpose)
	if h.Mirror == nil || source == "" {
		return nil
	}
	var missing []string
	busy := false
	for _, size := range sizes {
		key := variantKey(source, size)
		if variantWidth(size) == 0 {
			continue
		}
		if !h.Mirror.accepting(key) {
			busy = busy || h.Mirror.busy(key)
			continue
		}
		_, found, err := h.Mirror.Lookup(ctx, key)
		if err != nil {
			return err
		}
		if !found {
			missing = append(missing, size)
		}
	}
	if len(missing) == 0 && (saveColor == nil || busy) {
		return nil
	}
	budget := &reservation{memory: h.memory, ctx: ctx}
	defer budget.release()
	data, err := h.readWarmSource(budget, source)
	if err != nil {
		return err
	}
	if err := h.acquireResize(ctx); err != nil {
		return err
	}
	defer func() { <-h.resizeSlots }()
	img, format, err := decodeStill(data, budget)
	if err != nil || img == nil {
		return err
	}
	if saveColor != nil {
		if tint := posterColor(img); tint != "" {
			if err := saveColor(tint); err != nil {
				return err
			}
		}
	}
	var failures []error
	for _, size := range missing {
		key := variantKey(source, size)
		if err := ctx.Err(); err != nil {
			return err
		}
		if !h.Mirror.accepting(key) {
			continue
		}
		held := budget.held
		out, typ, err := encodeVariant(img, format, data, size, budget)
		if err == nil && typ == webpType {
			h.Mirror.offer(upload{raw: key, contentType: typ, data: out,
				name: ref.filename(size, typ, key), priority: true})
		}
		budget.put(budget.held - held)
		failures = append(failures, err)
	}
	return errors.Join(failures...)
}

func (h *Handler) acquireResize(ctx context.Context) error {
	select {
	case h.resizeSlots <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (h *Handler) readWarmSource(budget *reservation, source string) ([]byte, error) {
	wait := waitsFor("display")
	if data, _, ok := h.readBackup(budget, source, wait.backup, nil); ok {
		return data, nil
	}
	// Only network misses are paced. The worker shares both the source path
	// and the failure cooldown with the HTTP proxy.
	if err := h.paceWarmOrigin(budget.ctx); err != nil {
		return nil, err
	}
	data, _, _, err := h.readSource(budget, source, false, wait, nil)
	return data, err
}

func (h *Handler) paceWarmOrigin(ctx context.Context) error {
	h.mu.Lock()
	start := time.Now()
	if start.Before(h.warmNext) {
		start = h.warmNext
	}
	h.warmNext = start.Add(warmFetchGap)
	h.mu.Unlock()
	timer := time.NewTimer(time.Until(start))
	defer timer.Stop()
	select {
	case <-timer.C:
		return ctx.Err()
	case <-ctx.Done():
		return ctx.Err()
	}
}

// posterColor samples the already decoded bitmap. Average the pixels in its
// largest RGB bin, ignoring mostly transparent samples.
func posterColor(img image.Image) string {
	type bin struct{ count, r, g, b uint32 }
	var bins [4096]bin
	b := img.Bounds()
	for y := range 24 {
		for x := range 24 {
			r, g, blue, a := img.At(b.Min.X+(2*x+1)*b.Dx()/48, b.Min.Y+(2*y+1)*b.Dy()/48).RGBA()
			if a < 0xc000 {
				continue
			}
			r, g, blue = r*255/a, g*255/a, blue*255/a
			index := (r>>4)<<8 | (g>>4)<<4 | blue>>4
			target := &bins[index]
			target.count++
			target.r += r
			target.g += g
			target.b += blue
		}
	}
	var best bin
	for _, candidate := range bins {
		if candidate.count > best.count {
			best = candidate
		}
	}
	if best.count == 0 {
		return ""
	}
	return fmt.Sprintf("#%02x%02x%02x", best.r/best.count, best.g/best.count, best.b/best.count)
}
