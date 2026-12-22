-- 公开内容最后一次发布的时间，与作者编辑及审核的版本时间分开。
ALTER TABLE collections ADD COLUMN public_updated_at timestamptz;

-- 旧数据的 updated_at 可能是送审或退回时间。使用能确认的历史发布时间，
-- 若没有留存审核通过通知，则使用首次发布时间。
UPDATE collections SET public_updated_at = published_at WHERE status = 'published';

UPDATE collections c
SET public_updated_at = GREATEST(c.public_updated_at, approvals.approved_at)
FROM (
    SELECT collection_id, max(created_at) AS approved_at FROM notifications
    WHERE kind = 'collection_approved' AND collection_id IS NOT NULL GROUP BY collection_id
) approvals
WHERE c.status = 'published' AND c.id = approvals.collection_id;
