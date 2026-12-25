-- When the content was fetched. Rows from before this count as fetched in 1970, so content that can change is fetched
-- again and does not stand in for a failed refresh. Like V1, this must be able to run twice.
ALTER TABLE cache_entry ADD COLUMN IF NOT EXISTS fetched_at timestamptz NOT NULL DEFAULT 'epoch';
