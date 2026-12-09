package app

import (
	"context"
	"encoding/hex"
	"errors"
	"slices"
	"strconv"
	"time"

	"github.com/gin-gonic/gin"

	"moovie/internal/collections"
	"moovie/internal/imageproxy"
	"moovie/internal/ingest"
	"moovie/internal/jobs"
	"moovie/internal/media"
)

const imageWarmJob = "images.warm"

func (a *App) enqueueImageWarm(ctx context.Context) {
	if _, err := a.Queue.Enqueue(ctx, imageWarmJob, "", jobs.Options{}); err != nil {
		a.Log.Warn("图片预生成入队失败", "error", err)
	}
}

func (a *App) warmImages(ctx context.Context, _ jobs.Job) error {
	if a.images.Mirror == nil {
		return jobs.ErrSkip
	}
	ctx, cancel := context.WithTimeout(ctx, 6*time.Minute)
	defer cancel()

	type target struct {
		raw, title, purpose string
		colors              map[string][]int64 // 还没有海报主色的作品，按海报地址分组；空表示不用取色
	}
	var targets []*target
	bySource := map[string]*target{}
	var needColor map[int64]bool
	add := func(raw, title, purpose string, mediaID int64) {
		source := imageproxy.WarmSource(raw, purpose)
		if source == "" {
			return
		}
		t := bySource[source]
		if t == nil {
			t = &target{raw: raw, title: title, purpose: purpose, colors: map[string][]int64{}}
			bySource[source] = t
			targets = append(targets, t)
		}
		if purpose == "poster" && needColor[mediaID] {
			t.colors[raw] = append(t.colors[raw], mediaID)
		}
	}
	var charts [][]media.Card
	var ids []int64
	for _, kind := range append(slices.Clone(ingest.ChartKinds), ingest.ChartShortHot) {
		cards, err := a.Media.Chart(ctx, kind, 6)
		if err != nil {
			return err
		}
		charts = append(charts, cards)
		for _, card := range cards {
			ids = append(ids, card.ID)
		}
	}
	// 只给还没有主色的海报取色：各规格都已经生成过（比如先被访客看过）的海报，也要补上主色，
	// 而已经有主色的不用每小时重读一遍源图。
	needColor, err := a.Media.WithoutPosterColor(ctx, ids)
	if err != nil {
		return err
	}
	for rank := range 6 {
		for _, chart := range charts {
			if rank < len(chart) {
				card := chart[rank]
				add(card.Poster, card.Title, "poster", card.ID)
				if rank < 2 {
					add(card.Backdrop, card.Title, "still", card.ID)
				}
			}
		}
	}
	var failures []error
	for _, target := range targets {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		sizes := []string{"card", "thumb", "hero", "display"}
		if target.purpose != "poster" {
			sizes = sizes[1:] // card 是海报卡片专用的规格
		}
		var saveColor func(string) error
		if len(target.colors) > 0 {
			saveColor = func(tint string) error {
				for poster, ids := range target.colors {
					if err := a.Media.RecordPosterColor(ctx, ids, poster, tint); err != nil {
						return err
					}
				}
				return nil
			}
		}
		if err := a.images.Warm(ctx, target.raw, target.title, target.purpose, sizes, saveColor); err != nil {
			failures = append(failures, err)
		}
	}

	seen := map[int64]bool{}
	for _, order := range []string{"hot", "latest"} {
		lists, err := a.Collections.Browse(ctx, order, 6, 0)
		if err != nil {
			return errors.Join(append(failures, err)...)
		}
		for _, list := range lists {
			if !seen[list.ID] {
				seen[list.ID] = true
				if err := a.warmCollectionCover(ctx, list); err != nil {
					failures = append(failures, err)
				}
			}
		}
	}
	return errors.Join(failures...)
}

func (a *App) warmCollectionCover(ctx context.Context, list collections.Collection) error {
	key := list.CoverFingerprint()
	if key == "" || key == list.CoverKey {
		return nil
	}
	var sources [4]string
	for i, poster := range list.Covers {
		sources[i] = imageproxy.WarmSource(poster.URL, "poster")
		if sources[i] == "" {
			return nil
		}
	}
	return a.images.WarmCover(ctx, key, list.Title, sources, func(ctx context.Context) error {
		return a.Collections.RecordCover(ctx, list.ID, key, list.Covers)
	})
}

func (a *App) collectionCover(c *gin.Context) {
	id, err := strconv.ParseInt(c.Param("id"), 10, 64)
	key := c.Param("key")
	decoded, decodeErr := hex.DecodeString(key)
	if err != nil || id < 1 || decodeErr != nil || len(decoded) != 32 {
		key = ""
	}
	a.images.ServeCover(c, key, func(ctx context.Context) bool {
		return a.Collections.PublicCoverReady(ctx, id, key)
	})
}
