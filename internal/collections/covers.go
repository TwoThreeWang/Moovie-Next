package collections

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strconv"

	"moovie/internal/media"
)

// CoverFingerprint identifies the ordered public source set for this recipe.
// A provider's poster URL is the available version identifier for its image.
func (c Collection) CoverFingerprint() string {
	if c.Status != Published || len(c.Covers) != 4 {
		return ""
	}
	var sources [4]struct {
		ID  int64
		URL string
	}
	for i, poster := range c.Covers {
		sources[i].ID, sources[i].URL = poster.ID, poster.URL
	}
	b, _ := json.Marshal(sources)
	sum := sha256.Sum256(append([]byte("cover-v2\n"), b...))
	return hex.EncodeToString(sum[:])
}

func (c Collection) CoverImage() string {
	if c.CoverKey == "" || c.CoverKey != c.CoverFingerprint() {
		return ""
	}
	return "/collection-cover/" + strconv.FormatInt(c.ID, 10) + "/" + c.CoverKey
}

func (s *Store) PublicCoverReady(ctx context.Context, id int64, key string) bool {
	c := Collection{Status: Published}
	err := s.pool.QueryRow(ctx, `SELECT c.cover_key, `+collectionCovers+` FROM collections c
WHERE c.id = $1 AND c.status = 'published' AND c.cover_key = $2`, id, key).Scan(&c.CoverKey, &c.Covers)
	return err == nil && key == c.CoverFingerprint()
}

func (s *Store) RecordCover(ctx context.Context, id int64, key string, posters []media.Picture) error {
	_, err := s.pool.Exec(ctx, `UPDATE collections c SET cover_key = $2
WHERE c.id = $1 AND c.status = 'published' AND c.cover_key <> $2 AND `+collectionCovers+` = $3::jsonb`,
		id, key, posters)
	return err
}
