-- The media type that the upstream gave, which nothing verifies. NULL: it gave none, or none that is usable.
ALTER TABLE cache_entry ADD COLUMN content_type text CHECK (content_type ~ '^[!-~][ -~]{0,254}$');
