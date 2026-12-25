# Operations

## Accepting changed bytes for an immutable coordinate

A refusal is a WARN message that starts with "Security event, no content:
UntrustedContentException: The content on record is". It names the digest on
record, the digest offered, the repository and the path. The log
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

A message that starts with "Security event" says that nucleus refused something
an upstream did. The same words further on can come from a client, which chooses
the path at the end. Find out why before you change the configuration.

- **A host that is not allowed:** the upstream sends downloads to a host that is
  not in its `allowedHosts`. Registries move to other hosts now and then. Check
  with the registry's documentation that the host is theirs, then add it. A list
  replaces the known hosts, so name those you still need as well.
- **An address that is not public:** the upstream's name points into a private
  network. That is right for a registry of your own: add the address to
  `privateAddresses`. If it starts with `64:ff9b:`, your network reaches IPv4
  through NAT64, which makes every IPv4-only registry look like this. Permitting
  the range of your translator for the upstream, usually `64:ff9b::/96`, helps,
  but then also lets it lead to private IPv4 addresses. Otherwise your DNS is
  wrong or tampered with. nucleus went on to the next mirror if there is one, so
  the download may have worked.
- **A certificate that was refused:** it has expired, belongs to another name or
  comes from an unknown CA. nucleus went on to the host's other addresses, then
  to the next mirror if there is one, so the download may have worked. For a
  registry of your own with a private CA, set `caFile` to the CA's certificate
  as its operator gives it to you, never as the connection shows it. For a
  public one, something may be intercepting the connection.
- **Not https, a login in the URL, or a URL without a host:** the upstream
  redirected to a URL that nucleus never fetches. A host name with an underscore
  counts as none. No setting permits it.
- **Content that does not match its digest:** what arrived is not what the
  upstream announced. If it stays that way, its copy is damaged or replaced: use
  another mirror, and tell its operator.
- **Content that must be VERIFIED or CORRUPTION_CHECKED:** the upstream
  announced no digest that is strong enough. This is a gap in what it offers,
  not an attack.

nucleus knows private networks by their address ranges. It cannot tell that a
public address is one of yours, such as your own router's: keep it from those
with a firewall.

## What survives a crash

Once a client has received the last byte of a download, its content and its
index entry survive a crash of nucleus, of PostgreSQL or of the machine, power
loss included. This needs disks that honour a flush, and PostgreSQL with `fsync`
and `synchronous_commit` on, which is its default. A crash loses at most
downloads that were still running; they are fetched again. The first digest seen
for an immutable path is committed before its content is stored, and neither
eviction nor the clean-up at start removes it. Not promised: content altered in
place with the same length is not noticed.

## Starting with an empty store

If the index lists content and none of it is intact in the store directory,
nucleus refuses to start. Check first that the volume is mounted. If the files
really are lost, or the database was restored without them, stop nucleus, run
`BEGIN; DELETE FROM cache_entry; DELETE FROM blob; COMMIT;` and start again.
Never delete from `first_use`.

## Starting with an empty database

If the store directory holds content and nucleus's tables in the database are
empty, nucleus refuses to start: the record of which bytes each artifact had
first is probably lost with the database. Check first that nucleus uses the
right database, then restore it from a backup. Only if there is none, empty the
store directory and start again. From then on nucleus trusts the first bytes it
sees for every artifact.

## One nucleus per store

Run only one nucleus on a store directory and on a database. A second one would
remove the files and index entries of the first, and nucleus does not detect it.
This includes an upgrade in which the new instance starts before the old one has
stopped.
