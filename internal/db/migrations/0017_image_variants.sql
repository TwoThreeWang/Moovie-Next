ALTER TABLE media ADD COLUMN poster_color text NOT NULL DEFAULT ''
    CHECK (poster_color = '' OR poster_color ~ '^#[0-9a-f]{6}$');

-- This also covers legacy imports and changes outside the metadata stores.
CREATE FUNCTION clear_changed_poster_color() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.poster_color := '';
    RETURN NEW;
END;
$$;

CREATE TRIGGER media_clear_changed_poster_color BEFORE UPDATE OF poster ON media
    FOR EACH ROW WHEN (OLD.poster IS DISTINCT FROM NEW.poster)
    EXECUTE FUNCTION clear_changed_poster_color();

ALTER TABLE collections ADD COLUMN cover_key text NOT NULL DEFAULT '';
