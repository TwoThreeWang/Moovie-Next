ALTER TABLE notifications DROP CONSTRAINT notifications_kind_check;
ALTER TABLE notifications ADD CONSTRAINT notifications_kind_check
    CHECK (kind IN ('like', 'reply', 'follow', 'feedback', 'removed', 'muted', 'collection_approved', 'collection_returned', 'collection_removed', 'collection_favorite'));

CREATE UNIQUE INDEX notifications_collection_favorite_idx
    ON notifications (collection_id, actor_id)
    WHERE kind = 'collection_favorite';
