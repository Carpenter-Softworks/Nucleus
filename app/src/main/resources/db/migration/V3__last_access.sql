-- When the entry was last used, to the hour. Eviction goes by it.
ALTER TABLE cache_entry ADD COLUMN accessed_at timestamptz NOT NULL DEFAULT now();
