package ads

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
	"path"
	"regexp"
	"strings"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	_ "golang.org/x/image/webp"
)

const (
	ImagePrefix    = "/media-files/"
	MaxImageBytes  = 4 << 20
	maxImagePixels = 16_000_000
)

var (
	managedImagePath = regexp.MustCompile(`^/media-files/[0-9a-f]{32}\.(jpg|png|webp|gif)$`)
	ErrImageNotFound = errors.New("图片不存在")
	ErrImageInUse    = errors.New("图片正在被广告引用，请先修改或删除相关广告")
)

type Image struct {
	URL      string
	Filename string
	Size     int
	Uses     int
}

func (i Image) Key() string { return strings.TrimPrefix(i.URL, ImagePrefix) }

func (i Image) SizeLabel() string {
	if i.Size < 1024 {
		return fmt.Sprintf("%d B", i.Size)
	}
	if i.Size < 1024*1024 {
		return fmt.Sprintf("%.1f KB", float64(i.Size)/1024)
	}
	return fmt.Sprintf("%.1f MB", float64(i.Size)/(1024*1024))
}

func IsManagedImage(raw string) bool { return managedImagePath.MatchString(raw) }

// ListImages 只取素材元数据，图片内容由独立的图片请求读取。
func (s *Store) ListImages(ctx context.Context) ([]Image, error) {
	rows, err := s.pool.Query(ctx, `SELECT i.url, i.filename, octet_length(i.data),
    (SELECT count(*) FROM ads WHERE managed_image_url = i.url)
FROM ad_images i ORDER BY i.created_at DESC, i.url DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	list := []Image{}
	for rows.Next() {
		var i Image
		if err := rows.Scan(&i.URL, &i.Filename, &i.Size, &i.Uses); err != nil {
			return nil, err
		}
		list = append(list, i)
	}
	return list, rows.Err()
}

// UploadImage 验证实际的图片格式和尺寸，原样保存图片内容（包括 GIF 动画）。
func (s *Store) UploadImage(ctx context.Context, filename string, data []byte) (Image, error) {
	if len(data) == 0 || len(data) > MaxImageBytes {
		return Image{}, invalid("请选择不超过 4 MB 的图片")
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return Image{}, invalid("请选择有效的 JPG、PNG、WebP 或 GIF 图片")
	}
	if cfg.Width <= 0 || cfg.Height <= 0 || cfg.Width > maxImagePixels/cfg.Height {
		return Image{}, invalid("图片像素过多，请缩小后再上传")
	}
	ext := format
	if format == "jpeg" {
		ext = "jpg"
	}
	switch format {
	case "jpeg", "png", "webp", "gif":
	default:
		return Image{}, invalid("请选择 JPG、PNG、WebP 或 GIF 图片")
	}
	if _, _, err := image.Decode(bytes.NewReader(data)); err != nil {
		return Image{}, invalid("图片内容损坏或不受支持")
	}
	var key [16]byte
	if _, err := rand.Read(key[:]); err != nil {
		return Image{}, err
	}
	filename = strings.TrimSpace(path.Base(strings.ReplaceAll(filename, `\`, "/")))
	filename = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return -1
		}
		return r
	}, filename)
	name := []rune(filename)
	if len(name) > 180 {
		filename = string(name[:180])
	}
	if filename == "" || filename == "." || filename == "/" {
		filename = "图片." + ext
	}
	i := Image{URL: ImagePrefix + hex.EncodeToString(key[:]) + "." + ext, Filename: filename, Size: len(data)}
	_, err = s.pool.Exec(ctx, `INSERT INTO ad_images (url, filename, content_type, data) VALUES ($1, $2, $3, $4)`,
		i.URL, i.Filename, "image/"+format, data)
	return i, err
}

func (s *Store) ReadImage(ctx context.Context, url string) ([]byte, string, error) {
	if !IsManagedImage(url) {
		return nil, "", ErrImageNotFound
	}
	var data []byte
	var contentType string
	err := s.pool.QueryRow(ctx, `SELECT data, content_type FROM ad_images WHERE url = $1`, url).Scan(&data, &contentType)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, "", ErrImageNotFound
	}
	return data, contentType, err
}

func (s *Store) DeleteImage(ctx context.Context, url string) error {
	tag, err := s.pool.Exec(ctx, `DELETE FROM ad_images WHERE url = $1`, url)
	if isManagedImageFK(err) {
		return ErrImageInUse
	}
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return ErrImageNotFound
	}
	return nil
}

func isManagedImageFK(err error) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == "23503" && pgErr.ConstraintName == "ads_managed_image_fk"
}
