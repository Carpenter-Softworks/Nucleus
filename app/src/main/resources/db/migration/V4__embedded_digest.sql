-- The SHA-256 of other content that the content carries inside itself, which deny rules are compared with too. NULL: it
-- embeds nothing. Rows from before this need no value, because such content was refused until then. Like V1, this must
-- be able to run twice.
ALTER TABLE cache_entry ADD COLUMN IF NOT EXISTS embedded_sha256 text CHECK (embedded_sha256 ~ '^[0-9a-f]{64}$');
