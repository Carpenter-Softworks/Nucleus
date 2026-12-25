# Operations

## Accepting changed bytes for an immutable coordinate

A refusal is a WARN line that contains "The content on record is". It names the
digest on record, the digest offered, the repository and the path. The log
replaces control and formatting characters with `?`, so a path that shows one
may not be the real path: look it up in `first_use` by the digest on record.
Ask the publisher for the file's SHA-256 through a channel other than the
upstream:

- It is the digest offered: go on, and enter the publisher's value, not the one
  from the refusal.
- It is the digest on record: the upstream offers a wrong file. Change nothing.
- It is neither, or there is no answer: stop.

A path can come from anyone, so never paste one into an SQL statement or
straight into psql. Save this as `accept.sql` and run it with
`psql -X -f accept.sql`: it asks for each value and quotes it. Digests are 64
hex digits, without `sha256:`.

```sql
\set ON_ERROR_STOP on
\prompt 'Repository: ' repository
\prompt 'Path: ' path
\prompt 'Digest on record: ' recorded
\prompt 'Digest from the publisher: ' published
\prompt 'Date, who and why: ' why
WITH accepted AS (
    UPDATE first_use
    SET sha256 = lower(:'published'), note = concat_ws('; ', note, :'why' || ', was ' || sha256)
    WHERE repository = :'repository' AND path = :'path' AND sha256 = :'recorded'
    RETURNING repository, path
), dropped AS (
    DELETE FROM cache_entry USING accepted
    WHERE cache_entry.repository = accepted.repository AND cache_entry.path = accepted.path
)
SELECT count(*) AS accepted FROM accepted;
```

It has to report 1. With 0 nothing changed: the repository, the path or the
digest on record is wrong.

Do not delete the row in `first_use`: that trusts whatever arrives next.

## Security events from fetching

A line that contains "Security event" says that nucleus refused something an
upstream did. Find out why before you change the configuration.

- **A host that is not allowed:** the upstream sends downloads to a host that is
  not in its `allowedHosts`. Registries move to other hosts now and then. Check
  with the registry's documentation that the host is theirs, then add it. A list
  replaces the known hosts, so name those you still need as well.
- **An address that is not public:** the upstream's name points into a private
  network. That is right for a registry of your own: add its range to
  `privateAddresses`. For a public registry it means that your DNS is wrong or
  tampered with.
- **A certificate that was refused:** it has expired, belongs to another name or
  comes from an unknown CA. nucleus went on to the next mirror if there is one.
  For a registry of your own with a private CA, set `caFile`. For a public one,
  something may be intercepting the connection.
