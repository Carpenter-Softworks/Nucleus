-- The media type to send with the content, as the upstream gave it. NULL: none is sent.
ALTER TABLE cache_entry ADD COLUMN content_type text;
