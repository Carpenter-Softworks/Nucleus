CREATE TABLE blob (
    sha256 text   PRIMARY KEY CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    size   bigint NOT NULL CHECK (size >= 0)
);
CREATE TABLE cache_entry (
    repository   text NOT NULL,
    upstream     text NOT NULL,
    path         text NOT NULL,
    sha256       text NOT NULL REFERENCES blob (sha256),
    verification text NOT NULL
        CHECK (verification IN ('UNVERIFIED', 'CORRUPTION_CHECKED', 'VERIFIED')),
    PRIMARY KEY (repository, upstream, path)
);
CREATE INDEX cache_entry_sha256 ON cache_entry (sha256);
-- No foreign key to blob: this history outlives every cached file.
CREATE TABLE first_use (
    repository    text NOT NULL,
    path          text NOT NULL,
    sha256        text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    upstream      text NOT NULL,
    first_seen_at timestamptz NOT NULL DEFAULT now(),
    note          text, -- written only by the operator procedure
    PRIMARY KEY (repository, path)
);
