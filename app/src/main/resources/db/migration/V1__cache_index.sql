-- Every statement must be able to run twice: Flyway records a migration on another connection than the one it runs
-- on, so a crash can leave the tables without the record, and the next start runs the file again.
CREATE TABLE IF NOT EXISTS blob (
    sha256 text   PRIMARY KEY CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    size   bigint NOT NULL CHECK (size >= 0)
);
CREATE TABLE IF NOT EXISTS cache_entry (
    repository   text NOT NULL,
    upstream     text NOT NULL,
    path         text NOT NULL,
    sha256       text NOT NULL REFERENCES blob (sha256),
    verification text NOT NULL
        CHECK (verification IN ('UNVERIFIED', 'CORRUPTION_CHECKED', 'VERIFIED')),
    -- The media type that the upstream gave, which nothing verifies. NULL: it gave none, or none that is usable.
    content_type text CHECK (content_type ~ '^[!-~][ -~]{0,254}$'),
    -- When the entry was last used, to the hour. Eviction goes by it.
    accessed_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (repository, upstream, path)
);
CREATE INDEX IF NOT EXISTS cache_entry_sha256 ON cache_entry (sha256);
-- No foreign key to blob: this history outlives every cached file.
CREATE TABLE IF NOT EXISTS first_use (
    repository    text NOT NULL,
    path          text NOT NULL,
    sha256        text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    upstream      text NOT NULL,
    first_seen_at timestamptz NOT NULL DEFAULT now(),
    note          text, -- written only by the operator procedure
    PRIMARY KEY (repository, path)
);
-- One row once a store was opened with this database. Until then, content in a store directory is not this
-- database's, and the start is refused.
CREATE TABLE IF NOT EXISTS store_opening (
    only_row  boolean     PRIMARY KEY DEFAULT true CHECK (only_row),
    opened_at timestamptz NOT NULL DEFAULT now()
);
