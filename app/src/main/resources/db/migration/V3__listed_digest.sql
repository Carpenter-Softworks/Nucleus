-- The lists, such as apt's indexes, whose files are on record, and the digests that they gave. Both tables can be
-- emptied together at any time, but listed_digest never alone: a list on record is not read again. Like V1, this must
-- be able to run twice.
CREATE TABLE IF NOT EXISTS listing (
    repository text NOT NULL,
    upstream   text NOT NULL,
    path       text NOT NULL,
    PRIMARY KEY (repository, upstream, path)
);
-- Several digests of one file are alternatives.
CREATE TABLE IF NOT EXISTS listed_digest (
    repository text NOT NULL,
    upstream   text NOT NULL,
    path       text NOT NULL,
    sha256     text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    PRIMARY KEY (repository, upstream, path, sha256)
);
