CREATE TABLE ad_images (
    url          text PRIMARY KEY,
    filename     text NOT NULL,
    content_type text NOT NULL CHECK (content_type IN ('image/jpeg', 'image/png', 'image/webp', 'image/gif')),
    data         bytea NOT NULL CHECK (octet_length(data) BETWEEN 1 AND 4194304),
    created_at   timestamptz NOT NULL DEFAULT now()
);

-- 所有受管理的图片引用都受外键保护，包括已关闭的广告。
ALTER TABLE ads ADD COLUMN managed_image_url text GENERATED ALWAYS AS (
    CASE WHEN image_url ~ '^/media-files/[0-9a-f]{32}[.](jpg|png|webp|gif)$' THEN image_url END
) STORED;
ALTER TABLE ads ADD CONSTRAINT ads_managed_image_fk FOREIGN KEY (managed_image_url) REFERENCES ad_images(url);
CREATE INDEX ads_managed_image_idx ON ads (managed_image_url);
