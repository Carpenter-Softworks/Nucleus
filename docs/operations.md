# Operations

With [the compose file](deployment.md), run commands in `deploy/`. There,
`docker compose stop nucleus` stops Nucleus, `docker compose up -d --wait`
starts it and reports a failed start, and `docker compose restart nucleus`
applies a change to `nucleus.yaml`. `psql` is
`docker compose exec postgres psql -X -U nucleus nucleus`.

## Accepting changed bytes for an immutable coordinate

A refusal is a WARN message that starts with "Security event, no content:
UntrustedContentException: The content on record is". For an apt package that no
list names it says "expected one of" instead, followed by the digest that
`first_use` holds. It names the digest on record, the digest offered, the
repository and the path. The log replaces control and formatting characters with
`?`, so a path that shows one may not be the real path: look it up in
`first_use` by the digest on record. Ask the publisher for the file's SHA-256
through a channel other than the upstream:

- It is the digest offered: go on, and enter the publisher's value, not the one
  from the refusal.
- It is the digest on record: the upstream offers a wrong file. Change nothing.
- It is neither, or there is no answer: stop.

A snapshot file with a timestamp in its name is immutable too. If its publisher
deployed other bytes under the same name, they are refused like this until you
accept them.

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
    WHERE cache_entry.repository = accepted.repository
      AND (cache_entry.path = accepted.path OR starts_with(cache_entry.path, accepted.path || '.')
        OR starts_with(cache_entry.path, accepted.path || '/'))
)
SELECT count(*) AS accepted FROM accepted;
```

With the compose file, save it outside the checkout and run it with:

```sh
docker compose cp ~/accept.sql postgres:/tmp/accept.sql
docker compose exec postgres psql -X -U nucleus -f /tmp/accept.sql nucleus
```

It has to report 1. With 0 nothing changed: the repository, the path or the
digest on record is wrong. The file is fetched again when a client next asks for
it, and so are the checksum files and signatures beside it, which belong to the
old content. So is the metadata of a PyPI file. Its path is the file's with
`/metadata`, and it has a first use of its own: if it changed too, it is refused
like this, and you accept it the same way. For a wheel, its digest is that of
the `METADATA` file in the publisher's wheel. The project's page that Nucleus
stored can name the old digest until its `ttl` is over, and for `maxStale` after
that while the upstream is down. Clients refuse the file until then.

Do not delete the row in `first_use`: that trusts whatever arrives next.

## Security events from fetching

A message that starts with "Security event" says that Nucleus refused something
an upstream did, that an upstream no longer has what Nucleus has stored, or that
a [deny rule](#denying-a-package-or-a-file) applied. The same words further on
can come from a client, which chooses the path at the end. Find out why before
you change the configuration.

- **A host that is not allowed:** the upstream sends downloads to a host that is
  not in its `allowedHosts`. Registries move to other hosts now and then. Check
  with the registry's documentation that the host is theirs and sends downloads,
  then add it. A list replaces the [known
  hosts](../core/src/main/java/de/vptr/nucleus/core/config/DownloadHosts.java),
  so name those you still need as well.
- **A token realm:** the challenge of a container registry named a place to get
  a token that Nucleus does not ask. If it is `at another host than tokenHost`,
  see `tokenHost` under [Container images](#container-images); `allowedHosts`
  does not help. For any other reason no setting permits it. None permits a
  token service that redirects to another host either: the line then says
  `a request for a token that led to another host`, or
  `a host that is not allowed` with a host that sends no downloads.
- **An address that is not public:** the upstream's name points into a private
  network. That is right for a registry of your own: add the address to
  `privateAddresses`. If it starts with `64:ff9b:` or your NAT64 translator's
  own prefix, your network reaches IPv4 through NAT64, which makes every
  IPv4-only registry look like this. Permitting the range of your translator for
  the upstream, usually `64:ff9b::/96`, helps, but then also lets it lead to
  private IPv4 addresses. Otherwise your DNS is wrong or tampered with. Nucleus
  went on to the next mirror if there is one, so the download may have worked,
  or clients got the copy it has stored.
- **A certificate that was refused:** it has expired, belongs to another name or
  comes from an unknown CA. Nucleus went on to the host's other addresses, then
  to the next mirror if there is one, so the download may have worked, or
  clients got the copy it has stored. For a registry of your own with a private
  CA, set `caFile` to the CA's certificate as its operator gives it to you,
  never as the connection shows it. For a public one, something may be
  intercepting the connection.
- **Not https, a login in the URL, or a URL without a host:** the upstream
  redirected to a URL that Nucleus never fetches, the document of an npm
  registry names one as the link to a tarball, the page of a PyPI index as the
  link to a file, or a container registry as the place to get a token. A host
  name with an underscore counts as none. No setting permits it.
- **A URL above 8 KiB:** Nucleus asks for none, whether the upstream redirected
  to it or named it. No setting permits it: tell the upstream's operator. The
  line names the first mirror. If the web UI is on, its status page shows the
  reason at the mirror it came from, as long as nothing failed there since.
- **Content that does not match its digest:** fetch the file and its checksum
  files from the publisher's own server. An npm registry and a PyPI index have
  no such files: the digest is in the package's document, under `dist` of the
  version, or on the project's page, under `hashes` of the file and, for its
  metadata, under `core-metadata`, or `dist-info-metadata` where that is
  missing. For a p2 repository it is in the `artifacts` document of the
  directory, and a file that was replaced a short while ago fails until that
  document is fetched again: see [Eclipse p2](#eclipse-p2). For an apt
  repository it is in the `Packages` of the suite, or in `InRelease` for an
  index. If the `Packages` there names the digest that arrived, the package was
  published again: the new list has to pass Nucleus first, so run
  `apt-get update` once the `ttl` is over. If Nucleus had the package before,
  its new bytes have to be accepted after that. If the digest that was expected
  is the one in `first_use` and no list names it, see [Accepting changed
  bytes](#accepting-changed-bytes-for-an-immutable-coordinate). That of a
  container image is in the path. If one of them does not match there either,
  the published checksum is wrong, and no setting admits the file. Otherwise the
  copy of a mirror is damaged or replaced: tell its operator. The line names the
  first mirror, also where one of the others sent the file; only for an NVD feed
  does the reason start with the mirror that sent it. For a `maven-metadata.xml`
  it can also mean that the upstream was just replacing the file and its
  checksum: a request a minute later then works.
- **A data feed of NVD that was refused:** see
  [NVD data feeds](#nvd-data-feeds).
- **Content that must be VERIFIED or CORRUPTION_CHECKED:** the upstream
  announced no digest that is strong enough. This is a gap in what it offers,
  not an attack, and no setting admits the file. For Maven it means that the
  mirror has no checksum file beside the artifact that Nucleus can read, neither
  `.sha512`, `.sha256`, `.sha1` nor `.md5`. For a `maven-metadata.xml` only
  `.sha1` and `.md5` count. It can also mean that the mirror answered 401 or 403
  for those files, so check the login. For npm it means that the registry's
  document names neither an `integrity` in an algorithm that Nucleus knows nor a
  `shasum` for the version. For p2 it means that the `artifacts` document names
  no checksum for the artifact.
- **An unreadable digest, or none that can be checked:** the document of an npm
  registry names an `integrity` or a `shasum` for the version that is malformed,
  the `artifacts` document of a p2 repository a malformed checksum, or the page
  of a PyPI project no hash of the file that counts: see [pip and
  uv](#pip-and-uv). Nucleus does not download the file then, and no setting
  admits it: tell the operator of the registry, the repository or the index.
- **A document that was refused:** the line names a `RefusedDocumentException`
  and the reason. For Maven it is a `maven-metadata.xml` that is no XML, is cut
  off, has a DOCTYPE or exceeds a limit: mostly a web page that a mirror, or
  something on the way to it, sent with a 200. The line names that mirror's
  host: fetch the file from it yourself to see it. Clients get a 502 and keep
  their own copy. For npm it is a package's document, or the one that Nucleus
  reads for a tarball, that ends early or is otherwise no well-formed JSON, is
  not valid UTF-8 or exceeds a limit. The request for the document or the
  tarball gets a 502. The line names the first mirror, also where one of the
  others sent the document: ask each of them for `<name>` and
  `<name>/<version>`. For PyPI it is a project's page, refused for the same
  reasons, also where Nucleus reads it for a file or its metadata: ask each
  mirror for `<project>/` with `Accept: application/vnd.pypi.simple.v1+json`.
  For p2 it is one of the documents of a repository, or a JAR that does not hold
  it. That line names the first mirror too. For apt it is a `Packages` that
  cannot be unpacked or exceeds a limit, and it stays refused until the archive
  publishes another one. apt then tries another compression, if the archive has
  one. For a container image it is a manifest, refused for the same reasons as
  npm's documents or because the configuration inside it cannot be read, and the
  line names the mirror's host. It can also be a blob that begins like a JSON
  object and cannot be read as one, whose line names the first mirror, or the
  answer of the registry's token service, whose host the line then names. Not
  every refusal is such an event. For npm, PyPI and the manifest of a container
  image the line starts with "No content" if the answer is empty, starts with
  another JSON value than an object, such as an array, or has a second value
  after the object. For PyPI it also does if the answer is not sent as that
  type, as a web page is not, or if its `files` is no list of objects. For p2 it
  does if a JAR is only damaged, and it then names the mirror that sent it. For
  an `InRelease` of apt it does for any reason. For content that can change,
  clients get the stored copy instead of the 502 where [one may stand
  in](#when-an-upstream-fails), and the line then says so, but not after such an
  answer of a token service. No setting raises a limit.
- **Removed upstream:** the upstream says that content Nucleus has stored is
  gone. Somebody may have withdrawn it because it is compromised, or by mistake,
  or a private registry answers like this because a login expired. The line says
  whether the copy was kept or dropped, as the repository's `whenRemoved` has
  it. If a login expired, renew it in the configuration. Nucleus asks again
  after a minute at the earliest, so content that comes back is served again,
  and a copy that is kept logs this line up to once a minute. Stored content
  that never changes, such as a release file or an image by digest, is not asked
  for again, so it is still served until you [deny
  it](#denying-a-package-or-a-file). A stored NVD feed is not asked for again
  under its date either, and is served for as long as its `.meta` is.

Nucleus knows private networks by their address ranges. It cannot tell that a
public address is one of yours, such as your own router's, nor that one leads to
a private IPv4 address, as behind a NAT64 translator with a prefix of your own
inside `2000::/3`. Keep it from both with a firewall.

## Denying a package or a file

Deleting a compromised file does not help, since the next request fetches it
again. Deny it in the [configuration](nucleus.example.yaml) and restart Nucleus.
Clients then get a 403.

- **`deniedPaths` of a repository is the way to block a package.** Each path
  covers itself and everything below it, by whole segments and in its exact
  case: `org/example/lib/1.4.2` covers that version, but not `1.4.20`. So write
  a version in full, with p2's qualifier (`1.2.0.v20260101-1200`) and apt's
  revision (`5.6.1-1`), or deny the package. Leave out what `publicUrl` and the
  upstream's `url` already name, such as `maven2/` for Maven Central: Nucleus
  does not always notice it. No upstream is asked for a denied path. A version
  on PyPI can take one entry for each of its files. A data feed of NVD is denied
  by its file name, such as `nvdcve-2.0-2024.json.gz`, which covers it under
  every date. Its `.meta` is an entry of its own, and Nucleus still asks the
  upstream for it while only the feed is denied: it reads the `.meta` before it
  looks for the feed. So an entry for the `.meta` alone refuses the feed too.
  And while the `.meta` cannot be fetched and no stored copy may stand in, a
  request for a denied feed gets that failure, a 404, 502 or 503, instead of the
  403, and logs no denial.
- **In an npm repository, a path is a scope, a package or a version:**
  `'@example'`, `'@example/lib'`, `lib` or `lib/1.4.2`, as the tarball
  `lib-1.4.2.tgz` is stored. Quote one that starts with `@`. Nucleus does not
  start with another form, such as the path that a lockfile shows,
  `lib/-/lib-1.4.2.tgz`, or a part of a version, `lib/1.4`. The package's
  documents are stored as `lib/-/full` and `lib/-/abbreviated`; deny the
  package, not one of them.
- **In a PyPI repository, a path is a project or a file:** `zope-interface` or
  `zope-interface/zope_interface-8.7.tar.gz`. Write the project's name in lower
  case, with a single `-` in place of each run of `-`, `_` and `.`: Nucleus does
  not start with a rule whose project is written otherwise. The file's name
  keeps its exact case, and a rule for a file covers its metadata too. It also
  covers the file under the path that [a proxy index of
  uv](#a-proxy-index-of-uv) asks for, unless the file's name gives another
  project. A version covers none of its files: deny each of them, the wheels as
  well as the `.tar.gz`, or the project. A file that is added to the version
  later is not covered, so deny the project while it is in the wrong hands.
  Nucleus does not start with a rule whose second part does not end as an
  archive or an installer does, such as `zope-interface/8.7` or
  `zope-interface/zope_interface-8.7`. If an index has a file with another
  ending, deny its digest or the project. A mistyped name with such an ending is
  accepted and covers nothing: copy it from the project's page. The pages are
  stored as `zope-interface/-/json` and `zope-interface/-/html`; deny the
  project, not one of them.
- **In a p2 repository, a path starts with the kind of artifact:**
  `plugins/<id>` covers every version of a bundle in every directory, and
  `plugins/<id>/<version>` one version. `features/…` and `binary/…` work the
  same. A feature, its bundles and their source bundles have an id each, so each
  takes an entry. The id of a feature is the one in its file name, without the
  `.feature.group` that p2 adds to it elsewhere. Nucleus does not start with the
  path of an artifact's `.jar` in the URL, such as
  `releases/2026-12/plugins/<id>_<version>.jar`. A directory, such as
  `releases/2026-12`, covers the documents below it, and with them the artifacts
  that are not stored yet; a stored one is still served.
- **In an apt repository, a path is a package or one version of it:** `libfoo`
  or `libfoo/1.2-1`, as the file `libfoo_1.2-1_amd64.deb` has them. It covers
  every architecture, suite and archive of the repository. Copy the name from
  the file, since it can differ from what apt shows: the file leaves out the
  epoch of a version (`1:`). Where a file name does hold a colon, only the
  package can be denied. A digest is refused before the download if it is the
  only one that Nucleus has on record for the file, from a `Packages` that
  passed or from the file's first use, otherwise only at its end. If it is one
  of several on record, clients get nothing of the file before that. An index is
  cached by its hash, so a rule for its name covers nothing, and one for its
  directory works. If a list is asked for by its name, Nucleus reads the
  `InRelease` before it refuses the list. A source package has several packages,
  each with an entry of its own. Nucleus does not start with the path of a
  `.deb` in the URL, such as `pool/main/f/foo/foo_1.2-1_amd64.deb`, nor with
  `foo=1.2-1`. The path of a directory in the pool covers no package.
- **In an OCI repository, deny an image or a tag by its path:**
  `example-org/example-image` (the image and every image below that name) or
  `example-org/example-image/manifests/1.4.2` (one tag). Leave out `v2` and the
  path of `publicUrl`. **An official image of Docker Hub is `library/<name>`:**
  `nginx` alone covers only images of an organisation with that name. It is
  accepted without a line in the log, and `curl -I` for it gets a 403 all the
  same. Nucleus does not start with a name that is no image's, such as one with
  a capital letter, nor with a digest that is not whole. To check a rule with
  `curl -I`, ask for the URL with both, such as
  `https://oci.example.org/v2/quay.io/example-org/example-image/manifests/1.4.2`.
  A digest has a path too, `<image>/manifests/sha256:<hex>` or
  `<image>/blobs/sha256:<hex>`, but a rule for it leaves the same content open
  under tags and other names: use `deniedDigests`.
- **`deniedDigests` adds the same file under other paths and in other
  repositories.** Write each as `sha256:` and 64 hex digits. Use both if you
  know the digest. It covers exactly these bytes, and it is not enough alone for
  files above 64 KiB: if the upstream does not announce the SHA-256, as Maven
  Central mostly does not and an npm registry never does, Nucleus knows it only
  at the end of the download. Each request then downloads the file again, and
  clients get all of it but the last 64 KiB. That includes a stored index, a
  stored NVD feed, and a file that Nucleus had stored and has evicted since:
  deny a feed by its file name. npm unpacks a package while it downloads it, so
  its install fails but can leave some of the files in `node_modules`. The
  `sha256` in an NVD `.meta` is no digest for this list, since it is of the
  unpacked JSON and Nucleus goes by the `.json.gz` as it is stored. For a PyPI
  file whose page names its SHA-256, as that of pypi.org did for every file
  sampled, a digest is enough alone: Nucleus refuses the file before it
  downloads it, whatever its size. It does not cover the file's metadata, which
  is other content.
- **For a container image, put the digest of its manifest into
  `deniedDigests`.** That covers all of its tags. If only a tag is denied, the
  image can still be had by its digest and its other tags. Denying an index does
  not deny the images it lists: deny their digests too, or the image's whole
  name by its path. The digest of an image's configuration, which docker may
  show as the image's ID, works as well: it refuses the configuration's blob and
  every manifest that embeds it. A manifest that only names it can still be had,
  and the pull then fails. The layers of a denied image can still be had, also
  as part of another image: deny the digest of the layer that holds the
  malicious content as well.

The paths are those in the log, which are not always those of the URLs. This
finds the path and the digest of what Nucleus has stored, and of content that
never changes and that it once had, such as a release file, an npm tarball, a p2
artifact or an image by digest, but not a digest that was replaced as under
[Accepting changed bytes](#accepting-changed-bytes-for-an-immutable-coordinate):
that one is in the column `note` of `first_use`. A stored image manifest is also
found by the digest of the configuration inside it. Save it as `find.sql` and
run it with `psql -X -f find.sql`:

```sql
\set ON_ERROR_STOP on
\prompt 'Part of the path, or the SHA-256: ' wanted
SELECT repository, path, sha256 FROM first_use
WHERE strpos(lower(path || ' sha256:' || sha256), lower(:'wanted')) > 0
UNION
SELECT repository, path, sha256 FROM cache_entry
WHERE strpos(lower(concat_ws(' sha256:', path, sha256, embedded_sha256)),
  lower(:'wanted')) > 0
ORDER BY repository, path;
```

With the compose file, save it outside the checkout and run it with:

```sh
docker compose cp ~/find.sql postgres:/tmp/find.sql
docker compose exec postgres psql -X -U nucleus -f /tmp/find.sql nucleus
```

For a file at hand, `sha256sum` gives the digest. If Nucleus never had the
package, look up another one of the same format to see what its paths look like.

Nucleus does not start with an entry that cannot be a path, such as
`group:artifact:version`, `name@version` or one with a wildcard, nor with one
that it knows to cover nothing in the format of its repository. If it refuses a
path that the query shows, deny the path above it. It does not start with an
empty list either: remove the key together with its last entry.

**Read the log after each change and each upgrade.** With the compose file:

```sh
docker compose restart nucleus
docker compose up -d --wait
docker compose logs --since 5m nucleus | grep deniedPaths
```

The second command reports a failed start, which the first does not. Until the
entry is corrected, no repository is served. The log names the first entry that
is refused, and the next one only once that is corrected.

An entry that most likely covers nothing, but that a directory or an image with
an unusual name could match, is accepted with a WARN line, which names the line
of the file and says what the right form is. Maven's `org.example/lib/1.4.2`,
OCI's `library/debian/12`, p2's `org.example.core/1.2.0.v1` and apt's
`pool/main/f/foo` are such. If the entry is right, leave it: the line comes back
with each start, and no setting turns it off. An image's name can begin with a
host, such as `ghcr.io/example-org/example-image`, if the upstream is another
Nucleus or a project in Harbor.

No line does not mean that a rule works: Nucleus notices common mistakes, but no
mistyped name. So check each rule. If the repository needs a token, add `-u any`
and enter one that its `access` names. Without it, every request gets a 401 or
403, whatever the rules say:

- **A path:** ask with `curl -I` for a file that it covers, such as a `.pom` or
  `.jar`, the document of an npm package
  (`curl -I https://npm.example.org/lib`), the page of a PyPI project
  (`curl -I https://pypi.example.org/simple/zope-interface/`) or an apt package
  (`curl -I https://apt.example.org/debian/pool/libfoo_1.2-1_amd64.deb`). The
  answer is a 403. That does not show that the file exists, since a made-up path
  that the rule covers gets one too: copy the path from the query above, or the
  name of a PyPI file from the project's page. What Nucleus never serves, such
  as a directory, gets a 404 either way.
- **A digest:** download the file with `curl -f -o /dev/null` under a path that
  no path rule covers, or before you add the path rule. The answer is a 403, or
  the download breaks off. `curl -I` alone can get a 200.

The log then has a line that starts with "Security event, no content" and names
the rule: for a digest rule, look for the digest there. It comes with the first
request, and then at most once an hour for each repository and rule. For an
index or tag that is denied by its digest, Nucleus asks the upstream for new
content with every request, and clients get that once there is some. If there is
none because no upstream could be reached, the download broke off or what came
was refused, the same line says so.

A rule does not reach

- the caches of your clients;
- clients that have another source. Container clients that use Nucleus as a
  mirror go on to the registry itself once Nucleus refuses or fails: see
  [Keeping a denied image out](#keeping-a-denied-image-out). So does apt with a
  list that names the archive too: see [Going on to the archive without
  Nucleus](#going-on-to-the-archive-without-nucleus);
- what a client fetches by itself. A package can name a dependency by a URL or
  a git repository, and the document of a registry can send npm to any link for
  a package: the client asks there, not Nucleus. Only a network that leaves the
  clients no other way out prevents that;
- Tycho, for a bundle whose p2 repository names its Maven coordinates and the
  Maven repository that it is from. Tycho looks for it in the repositories of
  Maven's settings first, Maven Central among them, and does not ask Nucleus's
  p2 repository for it if one has the same file. So deny the bundle in Nucleus's
  Maven repositories too, by the path of its Maven coordinates, and leave builds
  no other Maven repository. Maven's option
  `-Dtycho.p2.transport.mavenmirror.enabled=false` is not enough. It turns off
  only that first look, and has no effect as a property in the pom. Tycho can
  still download the bundle as a Maven dependency, from the repositories of the
  pom too;
- Tycho, for a bundle that a bundle pool of the Eclipse Installer or of an
  Eclipse workspace holds for the user who runs the build. Tycho can take the
  same file from there;
- metadata, which can still list a denied version. A client that picks it fails
  until its user pins another one. A PyPI page lists a denied file too, and pip
  does not fall back to another version.

For Maven, `org/example/lib` is an artifact with all of its versions,
`org/example/lib/1.4.2` one version, and `org/example/lib/1.5-SNAPSHOT` every
build of that snapshot. A single build has no directory of its own: its
timestamped version, such as `1.5-20261226.101500-3`, stands only in the names
of its files. `org/example/lib/1.5-20261226.101500-3` therefore covers nothing
that is served, although a request made up below it gets a 403. Deny the whole
`1.5-SNAPSHOT`, or each file of the build below it, its checksum files and
signatures included. A rule for a `maven-metadata.xml` covers its checksum files
too, which Nucleus computes from it. One that names only such a checksum file
has no effect.

A rule removes nothing. What is still stored once the rule is gone is served
again, but until then it can be evicted like anything else. If the first file
under a path was the bad one, a digest rule keeps that path blocked, even when
the upstream has the right file by now. To get that, remove any path rule that
covers it and follow
[Accepting changed bytes](#accepting-changed-bytes-for-an-immutable-coordinate).
The digest on record is then the denied one. None is offered while the bad file
is stored, so go on if the publisher names another digest than that.

## After a mirror turned out to be compromised

Its wrong files passed the check, since the checksum files came from it too, or
for npm and p2 the documents, for PyPI the pages and for apt the lists that name
the digests. Do the following for each repository that named it.

Remove it from `upstreams`, or replace it if it is the only one, and restart
Nucleus. That alone is not enough: files that it sent as a fallback are still
served, and those that it sent as the first mirror are served again if it is
ever named first again. So make Nucleus forget what it has cached for the
repository, with its name in place of `maven`:

```sql
DELETE FROM cache_entry WHERE repository = 'maven';
```

For an apt repository, also delete the digests that the mirror's lists may have
named. Stop Nucleus before, since a list that it records meanwhile could end up
without its digests:

```sql
BEGIN;
DELETE FROM cache_entry WHERE repository = 'apt';
DELETE FROM listed_digest WHERE repository = 'apt';
DELETE FROM listing WHERE repository = 'apt';
COMMIT;
```

Everything is then fetched again from the mirrors that are left, as far as they
still have it. While none of them answers, clients get nothing, not even the
files that were right. Until you run the statement, they can get the wrong ones.
An apt package without a first use is unchecked until its list passes again; see
[apt](#apt) for how to have a list recorded.

Nucleus still goes by the bytes it saw first. So where the bad mirror sent a
wrong artifact first, the genuine one is now refused, and builds that need it
fail until you accept it. Settle each refusal as described under "Accepting
changed bytes for an immutable coordinate". Most likely the wrong one is on
record, but the publisher's SHA-256 decides, not this guess.

Clients keep what they downloaded and do not ask for it again, so not every
wrong artifact shows up as a refusal. This lists all artifacts that Nucleus
first saw since a day, right ones included; take the day on which the mirror was
added:

```sql
SELECT first_seen_at, path, sha256 FROM first_use
WHERE repository = 'maven' AND first_seen_at >= '2026-12-01'
ORDER BY first_seen_at;
```

Compare each digest with the publisher's. The list holds the one on record, so
for a wrong artifact it is the wrong one. Accept the publisher's as above,
delete the wrong file from the clients' local repositories and caches, and
rebuild what was built with it. A path that the publisher does not have at all
can be the mirror's invention: its `maven-metadata.xml` could list versions
and snapshot builds that were never published, and version ranges and
snapshots pick those. Accept nothing for such a path.

NVD's feeds, the tags of images and the [unchecked packages of apt](#apt) are
not in this list, since their first use is not recorded. For them the `DELETE`
is all there is to do in Nucleus; what a client took in the meantime stays with
it until it loads the feeds, pulls the tag or installs the package anew.

## Tokens for clients

Nucleus stores only the SHA-256 of a token. Make one for each person, machine or
CI system, so that you can withdraw each alone:

```sh
token="nucleus_$(openssl rand -hex 32)"
printf 'token:  %s\n' "$token"
printf 'sha256: %s\n' "$(printf %s "$token" | openssl dgst -sha256 -r | cut -d ' ' -f 1)"
unset token
```

Enter the hash and the last day under `tokens`, as in the
[example](nucleus.example.yaml). Set the clients up first: an anonymous
repository ignores tokens. Then put the token's name into `access` of each
repository that it is to open, instead of `anonymous` and not beside it, and
restart.

For Maven, `settings.xml` needs a server with the same id as the mirror. This
one takes the token from the environment variable `NUCLEUS_TOKEN`; the user name
can be anything:

```xml
<server>
  <id>nucleus</id>
  <username>ci</username>
  <password>${env.NUCLEUS_TOKEN}</password>
</server>
```

For npm and pnpm, see [npm and pnpm](#npm-and-pnpm), for pip and uv, [pip and
uv](#pip-and-uv), and for apt, [apt](#apt). For docker and other container
clients, see [Container images](#container-images).

dependency-check's command line takes any user name as `--nvdUser` and the token
as `--nvdPassword`. The token is then an argument of its Java process, which
other users of the machine can read. With an empty token, version 13.1.0 ends
with "Unsupported protocol in the NVD API Datafeed URL", whatever the URL. Its
other front ends were not tried.

To withdraw a token at once, set its `expires` to `2000-01-01` and restart,
which breaks off running downloads. The log then names each address that still
sends it. To replace a token, add a second one under a new name to the same
`access` lists and restart, and withdraw the old one once every client has the
new one. If you delete an entry, delete its name in every `access` too. Nucleus
does not start with an empty `access` or `tokens`.

All users of a token share its eight downloads of content that is not cached
yet, or up to 12 while Nucleus has little else to do. A second token gives a
large group of runners up to eight more. A third does not help with one
upstream, from which Nucleus runs 16 at most. These are the defaults of
`downloads` in [nucleus.example.yaml](nucleus.example.yaml).

The proxy has to pass `Authorization` on unchanged, so it cannot ask for a login
of its own in front of a repository that needs a token. A login in front of an
anonymous one needs a proxy that refuses a malformed `Host`, as the top of
[nucleus.example.yaml](nucleus.example.yaml) says.

Cached files stay readable to everyone whom `access` names, also those that came
through a login or a mirror that you removed since. So before you make a
repository anonymous that ever had an upstream with `credentials`,
`privateAddresses` or a secret in its URL, stop Nucleus, run the `DELETE` under
"After a mirror turned out to be compromised" for it, and start with the new
`access`.

### A login that reads only public content

A repository can be `anonymous` although its upstreams have `credentials`, if
each of these logins has `readsOnlyPublic: true`, as the comment under
`dockerhub` in the [example](nucleus.example.yaml) shows. With it you declare
that the login can read only what everyone can. Nucleus cannot check that.

For Docker Hub, a personal access token with the permission "Repo Public
Read-only" is such a login: by
[Docker's documentation](https://docs.docker.com/security/access-tokens/reference/)
it pulls images from public repositories, and it is the default for a new token.
"Repo Read-only" also reads your private ones. Not tried.

What can go wrong:

- The password or token also reads private images. Then everyone who reaches
  Nucleus can read them.
- A broader secret is put later into the same variable or file. Nucleus cannot
  notice that.
- Everyone who reaches Nucleus uses up the login's pull limit.

## npm and pnpm

Name the repository's `publicUrl` as `registry` in the client's `.npmrc`.
Nucleus serves the documents of packages and their tarballs, and nothing else of
a registry:

- **No audit.** `npm audit` and `pnpm audit` fail, and `npm install` skips its
  audit without a message. Set `audit=false` in `.npmrc`, which saves the
  requests for it, and audit with a tool that reads the lockfile, or against
  the registry itself. The registry's signing keys are not served either, so
  `npm audit signatures` cannot check through Nucleus.
- **No search, login, publishing or dist-tag commands.** They get a 404 or 405.
- **No document of a single version,** such as `lib/latest`. pnpm asks for it
  when it adds a package without a version while `minimumReleaseAge` is 0, and
  fails with the 404. `pnpm add lib@latest`, or a version or range, works.
- **Lockfiles name Nucleus, or need its documents.** The links in a package's
  document are built from `publicUrl`, and npm writes them to
  `package-lock.json`. With such a lockfile, `npm ci` asks only for the
  tarballs, and Nucleus serves a stored tarball however long the upstream is
  down. It fails where Nucleus cannot be reached, also with the public registry
  configured there. With `omit-lockfile-registry-resolved=true` in the `.npmrc`
  of those who write the lockfile, npm leaves the links out, keeps the checksums
  and asks the configured registry. `npm ci` then needs each package's document
  too. While the upstream is down, Nucleus serves a document until `ttl` and
  `maxStale` have passed since it last fetched it, which it does only when a
  client asks: after that, `npm ci` fails with a 502 although every tarball is
  stored. Whoever uses the setting sets `maxStale` to the longest outage that
  builds have to get through plus the longest time between two runs of `npm ci`:
  it asks for the abbreviated form of a document, which an `npm install` does
  not renew. pnpm's lockfile holds no links. A lockfile from elsewhere whose
  links name `registry.npmjs.org` works: npm asks the configured registry for
  those. One that names a file without its version, such as
  `express-3.0.0rc3.tgz`, gets a 404 for it.
- **The document of a package is refused if it links a version that is no
  semantic version.** If the upstream's document links a tarball for a version
  other than the likes of `1.2.3`, `1.2.3-rc.1` or `1.2.3+build.5`, clients get
  the stored document for as long as [it may stand in](#when-an-upstream-fails),
  and then a 502, so nothing new can be installed of the package. The tarballs
  of its other versions are still served, which a lockfile with links asks for.
  No such version turned up in a sample of the public registry.

A tarball is fetched from the link that the registry's document names. If the
upstream has `credentials`, Nucleus sends them with a link only if a document
from the upstream's own host names it and its path begins with the path of the
upstream's `url` or with one in its `credentialPaths`. Any other link gets no
login: Nucleus fetches it without one, if it is at the upstream's host or one of
its `allowedHosts`. A private tarball then fails as the registry answers such a
request: with a 502 after its 401 or 403, where the line that starts with
"No content" names the status, or with a 404 after its 404.

- A registry that keeps its tarballs outside its own path needs that path in
  `credentialPaths`. The registry of a GitLab group or instance links them below
  `/api/v4/projects/`, each under the number of its project, such as
  `/api/v4/projects/42/packages/npm/`, as seen on gitlab.com with public
  packages. List one such entry for each project, as the example file does: a
  project that is not listed gets no login. The entry `/api/v4/projects/` alone
  covers every project, also one created later, and all that the login may read
  of them. By its source, GitLab builds each link itself, from the project's
  number and the package's name and version, and takes nothing from a link that
  a publisher uploads, so there only the server could name a link into another
  project. Also by its source, it takes a deploy token as the password of such a
  login, and nothing in the routes read takes a personal access token that way.
  The source was read, not tried: no private package of GitLab was fetched
  through Nucleus, and nothing was published to it.
- The start of the path is compared as the link writes it, in its exact case, so
  an escape there, such as `%2F`, gets no login. If the registry writes a
  character of `url` itself as an escape, list a path that ends before it. Nor
  does a path get the login that, decoded once, has a `.` or `..` segment, also
  one that ends in `;`, or holds a `%`, `?`, `#`, a backslash, a space or
  anything outside printable ASCII, whatever is listed. Nor does a link in a
  document that a redirect to another host produced.
- Whoever can make the registry's documents name a link gets through Nucleus
  what the login may read below `url` and the listed paths, and what a redirect
  of the registry's host leads to from there, since the login stays with a
  redirect within that host. So list no more than the links need, and give the
  login no more than this repository needs to read.

A repository that needs a [token](#tokens-for-clients) takes it as the password
of a login, not as `_authToken`, which gets a 401. The user name can be
anything, and `_password` is the token in Base64:

```sh
printf %s "$NUCLEUS_TOKEN" | base64 -w0
```

Both clients read these lines from the user's `~/.npmrc`, here with the value
from an environment variable. In the `.npmrc` of a project, pnpm ignores a login
that names a variable:

```ini
//npm.example.org/:username=ci
//npm.example.org/:_password=${NUCLEUS_TOKEN_BASE64}
```

A package's document is fetched whole again once its `ttl` is over, and a new
version shows up that much later. The largest documents have tens of MB, so a
longer `ttl` than the default saves the most here.

After a change of `publicUrl`, stored documents keep their old links until their
`ttl` is over, and for `maxStale` after that while the upstream does not answer.
To drop them at once, stop Nucleus, run this with the repository's name in place
of `npm`, and start it with the new `publicUrl`:

```sql
DELETE FROM cache_entry WHERE repository = 'npm'
AND (path LIKE '%/-/full' OR path LIKE '%/-/abbreviated');
```

Tarballs stay. Lockfiles that were written through the old `publicUrl` still
name it.

## pip and uv

Set the clients up as the [README](../README.md#status) shows. pip also takes
the repository's `publicUrl` as `--index-url` or in `PIP_INDEX_URL`, and uv in
`UV_DEFAULT_INDEX`. The `url` of an upstream is an index itself too, such as
`https://pypi.org/simple/`, and not `https://pypi.org/`. Tried with pip 26.2.2,
25.1.1 and 22.1.2 and uv 0.14.0.

Nucleus serves the pages of projects, their files and the metadata of those
files. It asks every upstream for the JSON page of a project (PEP 691). A client
that does not ask for JSON, such as pip 22.1.2, gets an HTML page that Nucleus
writes from it. What it does not do:

- **No list of all projects and no search.** The repository's URL itself gets a
  404.
- **No upstream that sends only HTML.** Nucleus reads no HTML. PyTorch's index
  is such a one, and so are pypiserver and Gitea by their documentation or
  source. Artifactory sends JSON only when that is switched on. A page sent as
  `application/json` is refused too.
- **No signatures,** though a page can still say that a file has one.
- **Links other than those to the files are passed on as they are,** such as
  `provenance`, so they lead past Nucleus.
- **No view in a browser:** it downloads a page instead of showing it.

A file is served only if the page names a hash for it that Nucleus knows, which
is SHA-256, SHA-384, SHA-512, SHA-1 or MD5. All that it names must match, and if
one of them is malformed, none counts. Without a hash that counts, such as with
`blake2b_256` alone, the page still lists the file, and its download gets a 502
and a [security event](#security-events-from-fetching). pypi.org named a SHA-256
for every file sampled. The metadata of a file is offered only with such a hash
of its own; without one, the page says that there is none, and a request for it
gets a 404.

A file whose name Nucleus cannot serve is missing from the page, without an
error or a log line. A name may hold letters, digits, `.`, `_`, `+`, `!` and
`-`, begins with a letter, a digit or `_`, and does not end in `.metadata`. On
pypi.org, 36 of 448,083 file names in a sample of 1,999 projects did not fit:
old files of one project, with commas in their names. If the version also has a
source distribution, pip takes that without a word and builds it. Without one,
or with `--only-binary :all:`, it finds no such version.

A file is fetched from the link that the page names. A login in `credentials`
goes with it as with [npm's tarballs](#npm-and-pnpm): only from a page of the
upstream's own host, and only below the path of its `url` or one in its
`credentialPaths`. So if an index keeps its files outside the path of its `url`,
name their path there.

A repository that needs a [token](#tokens-for-clients) takes it as the password
of a login. The user name can be anything. pip reads it from `~/.netrc`, which
only its owner may be able to read (`chmod 600 ~/.netrc`):

```text
machine pypi.example.org
login ci
password TOKEN
```

uv takes it from `UV_INDEX_NUCLEUS_USERNAME` and `UV_INDEX_NUCLEUS_PASSWORD`
for an index with the name `nucleus` in `pyproject.toml`, and writes no token
into `uv.lock`:

```toml
[[tool.uv.index]]
name = "nucleus"
url = "https://pypi.example.org/simple/"
default = true
```

With such an index, `uv.lock` holds Nucleus's link for every file, with its
hash, size and upload time, and `uv sync --locked` works from it.

pip also takes the login in the index URL, but do not put it there: when pip
builds a source distribution, it passes that URL to a second pip as an argument,
which other users of the machine can read. That holds for `PIP_INDEX_URL` too.

With [Caddy's own CA](deployment.md#caddys-own-ca), name its root certificate to
pip in `PIP_CERT` and to uv in `SSL_CERT_FILE`. pip 22.1.2 does not pass
`--cert` on when it builds a source distribution.

uv asks for up to 50 files at once. Nucleus fetches eight at a time for one
client, or up to 12 while it has little else to do. It answers the others with a
503 after ten seconds, and uv gives up after three more tries, about 50 seconds
after it first asked. So a first install of many large files can fail, most
likely over a slow connection. Set `UV_CONCURRENT_DOWNLOADS=8` for it.

Where that cannot be set on every client, more places in the
[configuration](nucleus.example.yaml) do the same for one uv at a time:

```yaml
downloads:
  total: 128
  perUpstream: 64
  perClient: 50
```

This has a price. One file may then take only a 65th of a quota instead of a
17th, so one of 660 MB needs 40 GiB instead of 11. Check the repositories'
quotas too: a document that no longer fits is not refreshed any more, and is a
502 once `maxStale` is over. The pages that downloads are working on can take
four times the memory: see [Memory](deployment.md#memory). One client can hold
50 of an upstream's 64 places. The upstream sees up to 64 downloads at once from
one address, and it was not tried how registries take that.

A `uv.lock` that was written elsewhere can take uv past Nucleus. `uv sync
--frozen` downloads from the links in it, whatever index is configured, so
Nucleus sees no request and no deny rule applies. `uv sync --locked` refuses it
if another index is configured, and a plain `uv sync` writes it anew with the
links of that one. If none is configured, both take the links as they are. But
with Nucleus as [a proxy index](#a-proxy-index-of-uv) for the index that the
lockfile names, all three download through Nucleus. Only a firewall keeps
clients from other indexes for certain.

Whoever cannot reach Nucleus cannot install from a `uv.lock` that names it. For
a project that is shared with them, use Nucleus as [a proxy
index](#a-proxy-index-of-uv), or write another file: `uv export --frozen
--no-emit-project --format requirements-txt` writes the versions and hashes
without a link or an index. uv and pip install from that file. All of this was
tried with uv 0.14.0.

A project's page is fetched whole again once its `ttl` is over, and a new
release shows up that much later. Stored files need no upstream, but pip needs
the pages to find them. While the upstream is down, Nucleus serves a page until
`ttl` and `maxStale` have passed since it last fetched it, which it does only
when a client asks. Fetching the JSON page does not renew the HTML page, nor the
other way round. So set `maxStale` to the longest outage that builds have to get
through plus the longest time between two builds.

After a change of `publicUrl` or `artifactBaseUrl`, stored pages keep their old
links, as npm's documents do. To drop them at once, stop Nucleus, run this with
the repository's name in place of `pypi`, and start it with the new setting:

```sql
DELETE FROM cache_entry WHERE repository = 'pypi'
AND (path LIKE '%/-/json' OR path LIKE '%/-/html');
```

Files stay. A `uv.lock` that was written through the old `publicUrl` still names
it, unless uv wrote it through a proxy index.

### A proxy index of uv

uv can fetch through Nucleus and still write the links of PyPI into `uv.lock`,
so that the lockfile also works for those who cannot reach Nucleus. uv 0.14.0
calls this experimental and says so at each run. Name the place of PyPI's files
in the [configuration](nucleus.example.yaml) of the repository:

```yaml
artifactBaseUrl: https://files.pythonhosted.org/packages/
```

and Nucleus in `~/.config/uv/uv.toml` of each client, in place of a
`[[tool.uv.index]]` and `UV_DEFAULT_INDEX`:

```toml
[[proxy-index]]
name = "nucleus"
url = "https://pypi.example.org/simple/"
proxy-for = "https://pypi.org/simple/"
artifact-base-url = "https://pypi.example.org/simple/-/files/"
```

uv takes the login from the same two variables as above.

For an index other than PyPI, name its URL in `proxy-for`, and the place of its
files in two settings with the same value: in `artifactBaseUrl`, and in the
`artifact-base-url` of its `[[tool.uv.index]]` in `pyproject.toml`, without
which uv refuses a proxy index for it. Nucleus compares `artifactBaseUrl` with
the links on the index's page as text, with the host in lower case and without
the default port. A page that writes them otherwise does not match.

**Compare one link in the first `uv.lock` with the link of the same file on the
index's own page.** It has to be the same address, without the `#…` that a page
can add. If `artifactBaseUrl` differs from the index's `artifact-base-url`, or
the one in `uv.toml` does not end in `-/files/`, uv can write links that do not
exist, without an error, and the lockfile still installs through Nucleus. Then
correct the setting, and if it was `artifactBaseUrl`, drop the stored pages: see
the end of [pip and uv](#pip-and-uv). Delete `uv.lock` before you lock again,
since uv keeps the links in it. It then picks the versions anew too.

In a project whose default is another index than the one in `proxy-for`, uv
stops with an error, in `uv lock`, `uv sync` and `uv run` alike. Name the index
of `proxy-for` in the project's `pyproject.toml` too, as one that no package
uses by itself:

```toml
[[tool.uv.index]]
name = "pypi"
url = "https://pypi.org/simple/"
explicit = true
```

Without `artifactBaseUrl`, `uv sync --frozen` and `uv sync --locked` install
through Nucleus from a `uv.lock` that names PyPI, since they ask for the files
alone. Where uv needs a project's page, as `uv lock` does, it fails. With it,
the links on the project's page change for every client that asks for JSON, and
for uv without a proxy index those in a new `uv.lock`. Both kinds of links work,
whether the key is set or not.

A page that was stored before the key was set or changed keeps its links until
Nucleus fetches it again: once its `ttl` is over, or up to `maxStale` later
while the upstream is down. Until then, `uv lock` fails on a page from before
the key was set, and takes wrong links from one that was stored with a wrong
value. To drop such pages at once, see the end of [pip and uv](#pip-and-uv).

Nucleus finds the project in the file's name. For 69 of 461,024 files in a
sample of pypi.org, the name gives another project or none. Below `-/files/`,
Nucleus looks for such a file in the project that the name gives, which mostly
ends in a 404. A rule in `deniedPaths` for its own project or for the file does
not cover it there, so deny its digest too. `uv lock` fails if it picks a
version with such a file, even where an older version would do: pin another
version. It also fails if the version has a file that the upstream links
elsewhere than below `artifactBaseUrl`, such as one that came from a later
upstream with other links, or whose link Nucleus cannot take over, such as one
with a query.

## Container images

An image is named by `publicUrl` without `https://`, followed by its name at the
registry: `oci.example.org/library/alpine:3` for the repository at the root of
the host, `oci.example.org/ghcr.io/owner/image:1.0` for one under `ghcr.io/`.
Write `library/` out: Nucleus passes the name on as it comes, and Docker Hub
does not know `alpine` alone.

Nucleus serves manifests, by tag and by digest, and blobs:

- **No list of tags, no catalogue, no push and no referrers API**
  ([#102](https://github.com/Carpenter-Softworks/Nucleus/issues/102)).
  Signatures that are attached as the tag `sha256-<hex>` are served like any
  tag.
- **Some manifests are refused**, and the log line names the reason: one that
  names external URLs for its content (`A member "urls"`), one that carries
  other content inside itself (`A member "data" other than "e30="`, or `An
  embedded configuration that its type, digest and size do not describe`), one
  of the old schema 1 (`not the media type of a manifest`), one that is not one
  JSON object that Nucleus can read ([a security
  event](#security-events-from-fetching) in most cases), and one [above 1
  MiB](#when-a-file-is-larger-than-allowed). Clients would use what the first
  two name or carry past Nucleus, its deny rules and its log. Embedded content
  is refused also where it is harmless, and no setting lets it through. Two
  things pass: `e30=`, the empty object `{}`, and the image's own configuration
  in `config`, as Docker's official `debian` images have it, if it has the media
  type of one, is exactly what the digest and the size beside it say, is none
  that would be refused as a blob, and `deniedDigests` does not name it.
- **Some blobs are refused** as well: JSON that has such URLs or such content
  where a manifest has them (`A member "urls" as in a manifest`, or `A member
  "data" as in a manifest, other than "e30="`). containerd can use a manifest
  that it got as a blob, and Nucleus would not see it as one. The same goes for
  a configuration inside a manifest. The line starts with "No content", not with
  "Security event", but look at such an image: somebody may have hidden a
  manifest in it. Not served either is a blob that begins like a JSON object and
  that Nucleus cannot read, for example because it has more than 256 MiB or one
  value of more than 16 MiB, as a signed SBOM of more than 12 MiB has, which is
  [a security event](#security-events-from-fetching). Of 161 JSON blobs of 21
  public images, signatures and attestations included, Nucleus refused none on
  2027-01-01. Blobs and manifests that an older build of Nucleus stored are not
  looked at again.

**Nucleus fetches a token where a registry asks for one,** anonymously or with
the login in `credentials`, which only needs to pull. On 2026-12-27 `quay.io`,
`mcr.microsoft.com` and `registry.k8s.io` served the manifests of public images
without a token, and Docker Hub, `ghcr.io`, `public.ecr.aws` and
`registry.gitlab.com` asked for one. A login goes to the registry and to its
token service at `tokenHost`, and to no other host. No valid login was tried.
Set none for public images at `quay.io`: on that day it answered a made-up one
with a 401 also for an image that it serves without any. A repository with a
login can be `anonymous` only if the login [reads only public
content](#a-login-that-reads-only-public-content).

`public.ecr.aws` limits requests without a login: on that day it answered single
ones with a 429, to Nucleus as to `curl`, and served the same content a moment
later. Nucleus does not repeat such a request. The client gets a 502, unless [a
stored copy stands in](#when-an-upstream-fails), and has to ask again.

Nucleus uses a token for as long as the token service says, at least a minute
and at most an hour. So a login that was withdrawn at the registry can work that
long, or until Nucleus is restarted. If the registry answers such a token with a
403, or with a 401 that asks for no token, Nucleus still sends it until then:
restart Nucleus after you changed what the login may read.

- **`tokenHost`.** Nucleus asks for a token only at this host: by default the
  host and port of `url`, `auth.docker.io` for Docker Hub and `gitlab.com` for
  `registry.gitlab.com`. Set it for another registry whose challenge names a
  host of its own, as `tokenHost: auth.example.org`, or with a port as
  `host:port`. A login then goes to that host too, so check first that it is the
  registry's. Until it is set, such a request ends in a 502, without asking a
  later mirror, and the log has a [security
  event](#security-events-from-fetching) that names the host asked for, such as
  `auth.example.org:443: a token realm at another host than tokenHost`.
- **What a registry asks for.** This shows the challenge, with its `realm`,
  whose host `tokenHost` has to be, and its `service`:

  ```sh
  curl -sS -o /dev/null -D - https://registry-1.docker.io/v2/ |
    grep -i '^www-authenticate'
  ```

  This gets an anonymous token there and prints only the status of a request
  with it, which should be 200. For another registry, change the first two
  lines. It asks with a HEAD, which Docker Hub does not count as a pull:

  ```sh
  registry=registry-1.docker.io image=library/alpine tag=latest
  realm=https://auth.docker.io/token service=registry.docker.io
  token=$(curl -sS "$realm?service=$service&scope=repository:$image:pull" |
    sed -nE 's/.*"(access_)?token" *: *"([^"]*)".*/\2/p')
  oci=application/vnd.oci.image docker=application/vnd.docker.distribution
  printf 'Authorization: Bearer %s\n' "$token" |
    curl -sS -I -o /dev/null -w '%{http_code}\n' -H @- \
      -H "Accept: $oci.index.v1+json, $oci.manifest.v1+json" \
      -H "Accept: $docker.manifest.list.v2+json, $docker.manifest.v2+json" \
      "https://$registry/v2/$image/manifests/$tag"
  unset token
  ```

- **Download hosts.** On that day `mcr.microsoft.com` sent blobs to a host of
  the region (`westeurope.data.mcr.microsoft.com`), and `registry.k8s.io` sent
  manifests and blobs to other hosts. List them in `allowedHosts`; the log names
  a host that was refused. Nucleus knows those of Docker Hub, `ghcr.io`,
  `public.ecr.aws`, `quay.io` and `registry.gitlab.com`, as they were in
  December 2026. If such a registry moves its downloads, its blobs get a 502
  until you list the new host.
- **An image that Docker Hub or `quay.io` does not have** gets a 401 there, also
  with an anonymous token, and so a 502 here, as measured on that day. `ghcr.io`
  gave no token for one: its token service answered 403. An image that is
  withdrawn there therefore does not count as
  [removed](#security-events-from-fetching): stored tags stay, and can stand in
  while the registry is down. [Deny](#denying-a-package-or-a-file) the image to
  stop that.
- **An upstream below a path.** Nucleus asks for `<url>v2/<name>`, so `url`
  cannot name a path that follows the registry's own `/v2/`, such as a project
  in Harbor or the prefix of another Nucleus. Clients write it as part of the
  image name.
- **A repository that needs a [token](#tokens-for-clients)** takes it as the
  password of a login, with any user name: `docker login oci.example.org` or
  `podman login oci.example.org`. crane reads it from its input with
  `crane auth login -u any --password-stdin oci.example.org`, and stores it
  without asking Nucleus. `ctr` with `-u any` asks for it. Do not write it on
  the command line, as in `-u any:TOKEN`: other users of the machine can read it
  there. `ctr` sends the login to every host that asks for one, the registry
  itself included, if it goes on to that. On a host where any image repository
  needs a token, `/v2/` asks for a login and accepts a token that opens one of
  those. Docker's older image store asks there first and stops without a login,
  so it does not get the open images of that host either. Installations from
  before Docker 29 can still have it: `docker info` then names no
  `driver-type: io.containerd.snapshotter.v1` under "Storage Driver". The new
  store, containerd, podman and crane read the open images there without a
  login. If you have clients with the older store, give the repositories that
  need a token a host of their own.
- **A download that breaks off while Nucleus fetches the layer** is continued by
  docker and containerd. podman and crane fail: crane does not ask again, and
  podman asks for the rest and refuses the whole layer that Nucleus sends then.
  Pull again. Not tried with skopeo, which uses podman's library.
- **How fresh a tag is, and what it costs.** A tag is asked for again once `ttl`
  is over, 10 minutes by default, and an image by digest not while it is stored.
  Docker Hub counts each such download of a manifest as a pull, also when
  nothing changed, while a client's own check of a tag, a HEAD, is free there:
  measured on 2026-12-27 for a client without a login, with a limit of 100 an
  hour. So a tag in steady use costs six pulls an hour at the default, and one
  at `ttl: 1 hour`, which the [example](nucleus.example.yaml) sets for Docker
  Hub at the price of a tag that can be an hour old. A refresh that would cost
  none is [#79](https://github.com/Carpenter-Softworks/Nucleus/issues/79).
- **Large layers need a large quota,** since
  [one file may take a 17th of it](#when-a-file-is-larger-than-allowed) by
  default: a layer of 5 GiB needs a quota of 85 GiB or more.

### Keeping a denied image out

After a refusal, a client that is set up with Nucleus as a mirror goes on to the
registry itself and gets the image there. docker 29.10.2, the containerd 2.4.3
in it and podman 6.2.1 did so after a 403 and after a 401. By their source they
also do so after a 502, as for a manifest or a blob that Nucleus refuses for
what is in it, and while Nucleus is down. The [end-to-end
tests](decisions.md#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)
run each set-up below, containerd with `ctr` alone.

- **Every client: name images by Nucleus's host,** as above. The client then has
  nothing to go on to.
- **docker:**
  [`registry-mirrors`](https://docs.docker.com/docker-hub/image-library/mirror/)
  covers Docker Hub only, and docker goes past it after each refusal. Do not use
  it to keep an image out. Give the mirror a repository at the root of its host:
  one below a path was not tried. It has to be `anonymous`: docker's new image
  store sends a mirror no login at all, so it never uses one that needs a token.
  The older store sends it the login for Docker Hub. Do not put a Nucleus token
  in the place of that login: `docker login` sends it to Docker Hub.
- **containerd:** make Nucleus the `server` in
  [`hosts.toml`](https://github.com/containerd/containerd/blob/main/docs/hosts.md),
  not a `host`, after which the registry itself is used. For a repository under
  a path, write `server = "https://oci.example.org/v2/quay.io"` and
  `override_path = true`: containerd otherwise puts `/v2` after the path. `ctr`
  reads the file only with `--hosts-dir`, and goes to the registry without it.
- **podman, buildah and skopeo:** set `location` in a `[[registry]]` entry of
  [`containers-registries.conf`](https://github.com/containers/container-libs/blob/main/image/docs/containers-registries.conf.5.md),
  such as `prefix = "quay.io"` with `location = "oci.example.org/quay.io"`. Do
  not use `[[registry.mirror]]`, after which the registry itself is tried last.
  Tried with podman only.

As a second line, let a firewall allow only Nucleus to reach the registries,
their token services and their download hosts. That also holds for a client that
somebody set up differently.

## When an upstream fails

Stored content that never changes needs no upstream: release files, snapshot
files with a timestamp, npm tarballs, PyPI files, p2 artifacts, images by digest
and their layers, and the indexes and checked packages of apt. Content that can
change, such as a `maven-metadata.xml`, the page of a PyPI project, an index, a
tag, the `.meta` of an NVD feed, a document or the `p2.index` of a p2
repository, or an `InRelease` of apt, is asked for again once its `ttl` is over.
For as long as `maxStale` allows, clients get the copy that Nucleus has if

- no upstream can be reached, or each of them answers 5xx or 429;
- the download breaks off;
- only a later mirror answers, and with a 404 or 410;
- Nucleus has no place or no room for the download;
- Nucleus refuses what an upstream sent with a 200: a web page or another
  document that it does not serve, more bytes than allowed, or content whose
  checksum is missing or does not fit;
- the download takes longer than five seconds. It goes on, so a later request
  gets the new content.

After no upstream could be reached, or each answered 5xx or 429, the
repository's copies are served without asking for 30 seconds at a time. After
Nucleus refused what was sent, the copy of that one path is served without
asking for a minute.

Each download that fails like this logs a WARN line that starts with "Refresh
failed, serving the copy of", then the time that copy was fetched, and the
reason. If the reason is a [security event](#security-events-from-fetching), the
line starts with "Security event, refresh refused, serving the copy of". A
download that is only slow logs nothing, and neither do the requests in those 30
seconds or that minute. Clients are not told, so look for these lines, above all
for a `RefusedContentException`, a `RefusedDocumentException` or an
`UntrustedContentException` in them: a document that outgrew a limit, or a login
page that a registry sends with a 200, does not go away like an outage. This
lists the copies that were used more than an hour after they were fetched and
have not been replaced since. It leaves out checksum files and signatures, which
stay as they are, like the files they belong to, and NVD's feeds, which are
stored once for each of their dates:

```sql
SELECT repository, upstream, path, fetched_at FROM cache_entry c
WHERE accessed_at > fetched_at + interval '1 hour'
    AND NOT EXISTS (SELECT FROM first_use f
        WHERE f.repository = c.repository AND f.path = c.path)
    AND path !~ '(\.(asc|md5|sha1|sha256|sha512)$|\.json\.gz/)'
ORDER BY fetched_at LIMIT 20;
```

So a copy shows up an hour after it was fetched at the earliest. For a `ttl` of
more than an hour, put that in place of the hour. A copy stays in the list until
it is fetched again. If the URL or login of the repository's first upstream has
changed since, that never happens; `upstream` tells such entries apart. The
database's clock and that of Nucleus have to agree.

Content that can change and that a later mirror sends replaces the copy, even if
it is older. Nucleus then logs a WARN line that starts with "Later mirror
answered" and names the mirror's host: the first time for a repository and host,
and after that at most once an hour, so not for every document. For npm's
documents and NVD's `.meta` files that line is still missing
([#77](https://github.com/Carpenter-Softworks/Nucleus/issues/77)).

Once `maxStale` is over, clients get an error, in most cases a 502. A longer
`maxStale` makes copies usable again that are still stored.

A 401 or 403, or a redirect that was refused, does not lead to the copy: clients
get a 502, and a line that starts with "No content" or "Security event" says
why. If that answer takes longer than five seconds, clients get the copy and
only the line tells. There are two exceptions, where Nucleus goes on without the
file and the line does not name the 401 or 403: the checksum files of Maven's
metadata, without which it is refused, and the JAR of a p2 document, if the
plain XML in its place is then refused. So check the login too if the line says
that such metadata "must be CORRUPTION_CHECKED", or that such a document is
refused. After a 401 or 403, check the login of that upstream and, for an npm
tarball or a PyPI file, whether its link gets the login: see [npm and
pnpm](#npm-and-pnpm) and [pip and uv](#pip-and-uv). The token service of a
container registry counts as part of the mirror, and the line then names its
host.

## Reading the web UI

The UI is there only with a section `ui` in `nucleus.yaml`;
[The web UI](deployment.md#the-web-ui) says how to turn it on. Everyone who
passes the proxy's login sees the same. Nothing can be changed there, and no
cached file can be fetched through it.

### The status page

It shows what the configuration says and what Nucleus saw since it started.

- `Running since` is when the process started. What the page says about mirrors
  is counted from then and is gone after a restart.
- `Downloads from upstreams` is the number that run right now and the most that
  may run at once. Requests that wait for a place are not counted. One upstream
  and one client have lower limits of their own, so clients can wait and get a
  503 while this number is far from its limit: see "No place for a fill" under
  [When a client gets no file](#when-a-client-gets-no-file).
- `Store` is the `quota` of the configuration. The space in use is on the page
  about [the cache](#the-cache-page).
- The line about the start repeats the log line that begins with "Opening the
  store removed": files of downloads that never finished, files that no entry
  referred to, and entries whose file was missing or of another size. Only the
  last kind was content that clients could get; it is fetched again when one
  asks.
- The table of repositories repeats the configuration. `needs a token` does not
  say which token.

The table of mirrors has a row for each upstream of a repository, in the order
they are asked, such as `(1 of 2)`:

- `last answered at` is the last time a request to the mirror got an answer that
  Nucleus took as one. A 404 counts, and so does a 401 or 403: the line says
  that the mirror was reached, not that it had the file or took the login. For
  the token service of a container registry such a status counts as a failure.
- `last failed at` is the last request that failed before an answer began, with
  the reason, such as no connection, no answer in time, a 5xx or 429
  (`status 503`), a token service that gave no token
  (`status 403 to a request for a token`), or a file whose announced size is
  more than allowed. A later answer does not remove it, and does not say that it
  is over: the two can be about different files.
- `no answer and no failure since the start` means that no request to the mirror
  has ended yet. Nucleus asks an upstream only when a client asks for something
  that is not stored or is due again, and a later mirror only after the one
  before it failed. So such a mirror is not known to work.

What these lines leave out:

- What goes wrong with a file after its answer began: it breaks off, grows too
  large or is refused. For the page, the mirror answered. The log has it, see
  [When an upstream fails](#when-an-upstream-fails).
- A link that a mirror's document names, such as an npm tarball on another host,
  counts for that mirror, and so does the token service of a container registry.
  So a reason can name a host that is not the mirror's,
  and a link that Nucleus refuses to follow (`a host that is not allowed`) is
  listed as a failure although nothing was sent.
- Whether clients were served. With a stored copy that is still allowed they
  are, whatever the mirror does.

### The cache page

`Cache` shows what the index holds at that moment. Looking at it does not count
as using a cached file.

- `Store` is the size of all stored files. A file that several entries share
  counts once, so the sizes of the repositories can add up to more. They can
  also add up to less: a file that no entry refers to any more, such as one that
  a newer one replaced, is in `Store` until room is needed or Nucleus starts
  again. Running downloads are not in it, though they need room below the quota
  too.
- `Latest fetch` is in 1970 for entries from before Nucleus recorded the time.
- `Of an earlier upstream` counts the entries from before the URL or the login
  of the repository's first upstream was changed. Nucleus does not serve them
  unless it is changed back, and they stay until their room is needed. The other
  columns include them; the listing and the table of feeds do not.
- `Repositories that are not configured` are those that an earlier configuration
  had. Their entries stay in the same way.
- `NVD data feeds` has a row for each feed of which something is stored. `Date
  of the newest stored copy` is the date under which the copy that was fetched
  last is stored: the copy is of that date or newer. If the `.meta` was fetched
  later than the copy, the feed has not changed since, or no client has asked
  for the changed one, or its download failed. The page cannot tell whether NVD
  has a newer feed. `Denied` names a rule that covers the feed or its `.meta`.

### The listing

Where the name of a repository on that page is a link, it leads to the
repository's paths, one level and at most 100 names at a time. They are the
paths in the log and in `deniedPaths`, not the URLs of the clients:
[Denying a package or a file](#denying-a-package-or-a-file) says how they look
for each format.

- A name with a slash at its end stands for everything below it, and `Entries`,
  `Size` and `Latest fetch` are those of all of it. Without a link, its path is
  too long or has characters that a link cannot carry.
- `Denied` names the rule that covers the name. For an image's manifest, that
  can be the digest of the configuration inside it, which no column shows. A
  denied entry stays in the store until its room is needed and is not served,
  but a digest alone does not always keep the file from clients: [Denying a
  package or a file](#denying-a-package-or-a-file) says when. A name with a
  slash is marked only if a path in `deniedPaths` covers all of it: what
  `deniedDigests` covers is marked at the file alone.
- `Verification` is how far a digest that the upstream gave vouches for the
  file: `verified` with a SHA-256, SHA-384 or SHA-512, `checked for corruption`
  with only a SHA-1 or MD5, and `not verified` with none. An NVD feed is always
  `not verified`: Nucleus checks it against its `.meta`, but the digest there is
  of the unpacked content.
- `SHA-256` is the digest as `deniedDigests` takes it.
- `Last used` can be up to an hour behind: a use within an hour of that time is
  not recorded.

`The cache index did not answer in time.` with a 503 means that PostgreSQL could
not be read within ten seconds, or that two reads were running already, those
for a client that has left included. In the first case the log has a line that
begins with "The cache index could not be read for showing it". The cache page
reads the whole index, and a listing every entry of its repository. With a
million entries, the page and the first level of a listing each took up to three
and a half seconds on one machine.

## NVD data feeds

Nucleus serves NVD's yearly feeds and the modified feed, each as
`nvdcve-2.0-<name>.json.gz` with its `.meta`, and answers every other path with
a 404. It asks NVD without an API key. dependency-check needs the pattern of the
file names, as the [README](../README.md#status) shows: with the directory
alone, it asks for names that NVD does not have. No other client was tried.

A `.meta` is asked for again once its `ttl` is over. A feed is downloaded when
it is first asked for under the date in its `.meta`, and not again while it is
stored. So it is downloaded again after the date has changed, after it was
evicted and after it was refused. The log and the database name it by its file
name and that date, such as `nvdcve-2.0-2024.json.gz/2026-12-25T08:02:30Z`.
Feeds of earlier dates stay until the room is needed. A stored feed is found
through its `.meta` alone: while that cannot be fetched and no stored copy may
stand in, the feed gets the same failure.

Each feed is checked against the `.meta` that the same mirror sends just before
it, by its length and by the SHA-256 of its unpacked content. A feed that does
not fit is not stored, and the client's download fails or breaks off. The WARN
line says why:

- **"a feed and a .meta that do not belong together":** the feed declared
  another length than the `.meta` names, twice in a row. Most likely the
  upstream was replacing its files, and a later request succeeds. If it stays
  that way, the mirror may pack the feeds itself: what it then has to change is
  under "A GZIP header with optional fields" below.
- **"a feed of another length than its .meta names":** the same for a feed that
  declared no length, which Nucleus notices only while it downloads it. It does
  not ask a second time; the next request does.
- **"a feed older than the .meta that is stored":** this mirror is behind the
  one that the stored `.meta` came from. It passes once this mirror has caught
  up, once the mirror in front of it sends its feed again, or once the `.meta`
  itself is refreshed from this mirror.
- **"Security event" with "a .meta of the stored date that names another
  hash":** this mirror's feed of that date is not the one that the stored
  `.meta` describes, so it was not asked for. Either this mirror differs from
  the one that the stored `.meta` came from, or the upstream replaced a feed
  without a new date. The second passes once the `.meta` is asked for again; for
  the first, compare the mirrors' `.meta` by hand.
- **"not the .meta that was asked for":** the answer does not name a date, a
  size and a SHA-256 as NVD's files do. Some servers answer with a web page.
- **"Security event" with "a damaged GZIP", or with "The content has" and two
  digests:** the feed cannot be unpacked, or unpacks to other content than its
  `.meta` names. If it stays that way, check the upstream by hand.
- **"Security event" with "a GZIP that was refused":** the reason follows.
  - "A GZIP header with optional fields, which are not read": `gzip` writes into
    the header the name of the file it packs, so a mirror that packs the feeds
    itself can cause this with every request. Have it pass on NVD's files and
    their `.meta` unchanged, or pack with `gzip -n` and name the new size in the
    `.meta`, as `gzSize`. If the mirror does not pack the feeds itself, compare
    its file with NVD's.
  - "Larger than the 2147483648 bytes allowed": the feed has more than 2 GiB,
    packed or unpacked, which no quota admits. The largest feed unpacked to
    705 MB on 2026-12-26, so suspect the file, and compare it with NVD's.

  If NVD's own files do either, a newer Nucleus is needed.

To check a feed by hand, compare the SHA-256 of its unpacked content with the
`sha256` line of its `.meta`, case aside. That is not the digest that
`deniedDigests` takes, which is the one of the `.json.gz` itself:

```sh
curl -fsSO https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-2003.json.gz
gzip -dc nvdcve-2.0-2003.json.gz | sha256sum
curl -fsS https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-2003.meta
```

While a new `.meta` is stored and its feed cannot be fetched, clients get a 502
for the feed and not the one of the earlier date, which a client that goes by
the date would record under the new one. To deny a feed, see
[Denying a package or a file](#denying-a-package-or-a-file).

A feed has to fit into a 17th of the smaller quota that applies to it, the
store's or the repository's, like
[any file](#when-a-file-is-larger-than-allowed). On 2026-12-26 the largest one,
that of 2026, had 59 MB, which needs a quota of 1 GiB, and all yearly feeds
together had 261 MB.

## Eclipse p2

Nucleus serves every p2 repository that lies below the upstream's `url`, each at
the same path below `publicUrl`. With `https://download.eclipse.org/` as the
upstream, `https://p2.example.org/releases/2026-12` is the release train of that
name. For each it serves `p2.index`, the documents `content.jar`,
`artifacts.jar`, `compositeContent.jar` and `compositeArtifacts.jar`, and the
artifacts at `plugins/<id>_<version>.jar`, `features/<id>_<version>.jar` and
`binary/<id>_<version>`. Every other path gets a 404 without a request to the
upstream. That includes the documents as `.xml` and `.xml.xz`: a client then
asks for the JAR, which Nucleus also has where the upstream offers only the
`.xml`. A repository that offers its documents only as `.xml.xz` is not served,
nor is an artifact whose version is not three numbers, with or without a
qualifier. Nor are the artifacts of a site that keeps them outside these three
folders, as PyDev's does and every site that is hosted as a GitHub release
([#164](https://github.com/Carpenter-Softworks/Nucleus/issues/164)).

Nucleus writes each document anew, so that clients stay at Nucleus:

- **Name the root of a host as `url`,** not one release. A composite repository
  names its children by their addresses, and they often lie elsewhere on the
  host. An address that the `url` covers becomes one below `publicUrl`. One with
  a query, a fragment or a user name never counts as covered, nor does one that
  has a character that needs an escape, or a directory named `-`, after the
  `url`. An address of more than 8 KiB is never covered either, and counts as
  one that names no host.
- **For addresses on another host, configure a p2 repository for that host.**
  Nucleus then leads to it, also from the documents of other repositories. So
  clients can see the `publicUrl` of a repository that they may not read: its
  `access` still applies.
- **A child that no p2 repository here covers** keeps its place in the
  composite, with an address below `<publicUrl>-/outside/` that ends in the name
  of its host, or in `no-host`, and answers with a 404. p2 logs "No repository
  found at" with that address and goes on, or fails if the composite asks for
  that.
- **A reference that no p2 repository here covers is left out,** and so is every
  mapping rule whose output does not start with `${repoUrl}/`. Nucleus logs a
  line that starts with "Left out of" and names the repository, the document and
  the host, or says that there is none. For a repository, it names the same host
  for the same reason at most once an hour, so not for every document. One
  document causes at most 20 of these lines. Look for them when a build resolves
  directly but not through Nucleus. If one names a reference and its host,
  configure a repository for that host if you want it.
- **Lists of mirrors and addresses for statistics are left out,** and so are the
  properties `artifact.reference` and `p2.blobstore.name`, which name another
  place for artifacts. Clients would ask those hosts themselves. So the project
  does not learn of the downloads.
- **Links for people are passed on,** such as those to a licence or to the
  description of an update. An Eclipse that shows one asks its host.
- **What is installed keeps the original addresses.** An instruction in a
  document that adds an update site is passed on as it is. So an Eclipse that
  was installed through Nucleus looks for updates at the original site, unless
  you change its list of sites.

A document is refused if its JAR is damaged, if its root is not `repository`, or
if a name in it has a prefix. If it is no XML, has a DOCTYPE or exceeds a limit
of the parser, that is a [security event](#security-events-from-fetching) as
well.

The checksums of an artifact are those in the `artifacts` document of its
directory. Nucleus reads that document, through the cache, when it does not have
the artifact yet. A stored artifact is served without it, also while the
upstream is down.

- **An artifact that the document does not list gets a 404,** and so does one
  that it lists only in a packed form.
- **An artifact for which the document names no checksum is refused.** Nucleus
  reads those named `download.checksum.sha-256`, `…sha-512`, `…sha-1` and
  `…md5`, and `download.md5`.
- **The document can be older than the upstream** by the repository's `ttl`. If
  the upstream replaces a file in that time, the new one does not fit the old
  checksum: it is refused until the document is fetched again.
- **A version that was published again with other bytes** fails at the client,
  which compares the bytes with the new document, while Nucleus still has the
  old ones and logs nothing. See [Accepting changed
  bytes](#accepting-changed-bytes-for-an-immutable-coordinate).

p2 itself downloads the documents again whenever it loads a repository, since it
compares only `Last-Modified`, which Nucleus does not send. They come from the
store. For each, p2 logs the warning "Server returned lastModified <= 0", which
needs nothing done. The p2 director and Tycho are tested with Nucleus; a
repository that needs a token was not tried.

After a change of `publicUrl`, or of the p2 repositories that are configured,
stored documents keep the old addresses until their `ttl` is over, and for
`maxStale` after that while the upstream does not answer. To drop them at once,
stop Nucleus, run this, and start it again. It reaches every p2 repository,
since the documents of each can name the others:

```sql
DELETE FROM cache_entry
WHERE path ~ '(^|/)(content|artifacts|compositeContent|compositeArtifacts)\.jar$'
AND path NOT LIKE '%/-/%';
```

Artifacts stay.

## apt

Nucleus serves every apt repository that lies below the upstream's `url`, each
at the same path below `publicUrl`. An archive on another host needs a
repository of its own. Tried with apt 3.0.4 of Debian 13, and by hand with
2.6.2, 2.8.4, 3.2.1 and 3.3.9. Nucleus serves `InRelease`, every file that it
lists, also under `by-hash`, and the packages (`.deb`). apt goes on checking the
signature of `InRelease`, and every file against it. Nucleus does not check the
signature. So a source with `[trusted=yes]` or `Trusted: yes` has nobody who
checks.

What a client needs:

- **The key of the archive,** in `Signed-By`, as without Nucleus.
- **`ca-certificates`,** which small images such as `debian:trixie-slim` lack:
  without it, apt trusts no `https` server. Install it from the archive itself
  first, or copy the certificates into the image. With Caddy's own CA, the
  client needs [that certificate](deployment.md#caddys-own-ca) as well.
- **A token,** if the repository needs one, in a file such as
  `/etc/apt/auth.conf.d/nucleus.conf` that only root can read. The login can be
  anything:

  ```text
  machine apt.example.org
  login ci
  password nucleus_…
  ```

- **`/` for a flat repository,** one without `dists`: write `deb URL /`, not
  `deb URL ./`, which asks for a path that Nucleus refuses with a 400.

These are not served, and get a 404 unless something else is said:

- **Source packages, `.udeb` and `.ddeb` files, and the installer's files**
  ([#129](https://github.com/Carpenter-Softworks/Nucleus/issues/129)). Nucleus
  first asks the archive for an `InRelease` beside such a file, so it is a 502
  while the archive does not answer, or answers that with a 403. The list of
  source packages, `Sources`, is served.
- **A package whose file name holds a `%`,** as in `foo_1%3a2.0_amd64.deb`: it
  gets a 400.
- **Index patches,** such as `Packages.diff/`
  ([#130](https://github.com/Carpenter-Softworks/Nucleus/issues/130)), and a
  `Packages` in another compression than `.gz` and `.xz`. apt then downloads the
  full index, or the next compression, which it shows as an `Err` line without
  failing. If an archive has a `Packages` only as `.bz2`, it is not served.
  Asked for by its hash, such a list is downloaded and stored before the 404. In
  a flat repository, the path of a list under `by-hash` does not say which list
  it is, so there each one in another compression is a 404.
- **An archive without an `InRelease`,** such as Jenkins's
  ([#166](https://github.com/Carpenter-Softworks/Nucleus/issues/166)), and a
  suite with a slash in its name.
- **An archive whose `InRelease` names neither SHA-256 nor SHA-512:** its
  `InRelease` is a 502.

Configure these:

- **`allowedHosts` where an archive sends its files from another host.** For
  `https://pkgs.k8s.io/` that is `prod-cdn.packages.k8s.io`.
- **A `maxStale` below the time for which the archive's lists are valid.** An
  `InRelease` can name the day until which it counts (`Valid-Until`), about a
  week for Debian's updates and security updates. Nucleus does not look at it.
  apt refuses a list that is past it, and the error does not say that the
  upstream was down. With `5 days`, clients get a 502 before that.
- **`apt-get update --error-on=any` in builds.** By default, `apt-get update`
  ends with success if it cannot reach Nucleus at all, and goes on with its old
  lists. A 502 makes it fail either way.

Which packages Nucleus checks:

- **When a `Packages` passes, Nucleus records the SHA-256 of each file in it.**
  It checks a package against that before it stores it for good.
- **A package without such a record is served unchecked,** and fetched again
  once the `ttl` is over. apt still checks it. That happens after the records
  were emptied or an older dump was restored, for a client that got its lists
  elsewhere, in a flat repository whose source names a directory
  (`deb URL dir/`), and where the list gives no SHA-256 for it. A package that
  Nucleus has checked before stays bound to the bytes it had then. The log does
  not tell of an unchecked one, but its path ends in `/unverified`:

  ```sql
  SELECT repository, path, fetched_at FROM cache_entry
  WHERE path LIKE '%.deb/unverified' ORDER BY path;
  ```

- **To have a list recorded,** ask for it by a name that `InRelease` has. That
  works for every client from then on:

  ```sh
  curl -f -o /dev/null https://apt.example.org/debian/dists/trixie/main/binary-amd64/Packages.xz
  ```

- **The records are never deleted,** and the store's `quota` does not count
  them. A list of 64,755 packages takes 32 MB, and a hostile archive can make
  one take far more. This shows their size:

  ```sql
  SELECT pg_size_pretty(pg_total_relation_size('listed_digest'));
  ```

  To free the room, run `TRUNCATE listed_digest, listing;`, always both tables
  and in this order, since the other one can fail while Nucleus records a list.
  Packages that Nucleus has not checked before are then unchecked until their
  list passes again.

A failed update has one of these causes:

- **`502 Bad Gateway` for an `InRelease`, and "is no longer signed":** Nucleus
  got no list that it serves. Its log names the reason. It uses a stored copy
  only for [some failures](#when-an-upstream-fails) and within `maxStale`: for a
  web page, but not for a 401 or a 403. Nothing is wrong with the signature, and
  apt keeps the lists it has.
- **A timeout at the first update after the archive changed:** Nucleus sends
  nothing of a `Packages` until it has all of it, and apt waits 30 seconds. It
  asks again several times, while Nucleus goes on with the download. If that is
  not enough, raise `Acquire::http::Timeout` and `Acquire::https::Timeout` in
  the client's configuration, or run the update again.
- **`Hash Sum mismatch` for a package:** apt got other bytes than its list
  names. If the path ends in `/unverified`, delete that entry, or wait for the
  `ttl`, and for `maxStale` after that while the archive does not answer.
  Otherwise the archive published the version again with other bytes: see
  [Accepting changed
  bytes](#accepting-changed-bytes-for-an-immutable-coordinate).
- **A 502 with "the index has moved on" in the log:** the archive replaced the
  list after Nucleus had fetched `InRelease`, and has no `by-hash`. It passes
  once the `ttl` is over, and a shorter `ttl` makes it rarer. If it stays, fetch
  the list from the archive yourself: it may send a web page.
- **A 502 with "The content on record is" for a package:** see [Accepting
  changed bytes](#accepting-changed-bytes-for-an-immutable-coordinate).

### Going on to the archive without Nucleus

With `publicUrl` in place of the archive's host, as above, a client gets nothing
while Nucleus is down. apt's `mirror` method takes a list on the client that
names the archive as well. This writes one, with the tab that apt wants before
`priority`; apt tries the lowest number first:

```sh
mkdir -p /etc/apt/mirrors
printf '%s\tpriority:%d\n' \
  https://apt.example.org/debian 1 \
  https://deb.debian.org/debian 2 > /etc/apt/mirrors/debian.list
```

The source names the list, here in `/etc/apt/sources.list.d/debian.sources`:

```text
Types: deb
URIs: mirror+file:/etc/apt/mirrors/debian.list
Suites: trixie trixie-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
```

These settings belong to it, in `/etc/apt/apt.conf.d/90nucleus`:

```text
Acquire::PDiffs "false";
Acquire::CompressionTypes::Order { "xz"; "gz"; };
```

Without them, apt gets index patches, and a `Packages` as `.bz2`, from the
archive, since Nucleus answers both with a 404. Nucleus then never sees that
list, and serves the packages that only it names [unchecked](#apt).

Each source needs a list of its own, `debian-security` too. apt then asks
Nucleus for every file, and the archive only for a file that Nucleus did not
give it. It checks what the archive sends in the same way. The
[end-to-end
tests](decisions.md#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)
run such a list with apt 3.0.4.

**Such a list goes past Nucleus's rules.** apt goes on after a download that
failed, and a refusal is one:

- **A denied package is installed from the archive,** after Nucleus's 403. To
  keep a package out, leave the archive out of the list, or let a firewall allow
  only Nucleus to reach it.
- **So is a package that Nucleus cut off** because its bytes were wrong. apt
  asks Nucleus for it four times first.
- **A missing or expired token goes unnoticed:** after a 401, apt gets
  everything from the archive.
- **Nucleus learns no checksums from a list that apt got from the archive,** as
  while Nucleus was down. It serves the packages that only this list names
  [unchecked](#apt) until the list passes through it.

apt ends with success each time, `apt-get update --error-on=any` too. Only lines
that start with `Ign:` and name Nucleus's host show that it went past Nucleus.

**While Nucleus is down, each command waits before it goes on,** since apt tries
Nucleus four times unless it gets an answer such as a 502. Measured on
2026-12-30 with apt's own time limits, for an update of one suite and then for
one package:

| Nucleus | Update | Package |
| --- | --- | --- |
| is stopped behind its proxy, which answers 502 | 1 second | under 1 second |
| refuses the connection, or its name is not found | 14 seconds | 7 seconds |
| is on a machine of the client's network that is off | 17 seconds | 10 seconds |
| is behind a firewall that drops packets | 44 seconds | 37 seconds |
| accepts connections and sends nothing, over `https` | over 4 minutes | over 2 minutes |

Five packages in one command took no longer than one when the connection was
refused; the other cases were tried with one alone. A shorter
`Acquire::https::Timeout` than apt's 30 seconds helps in the last case: with 5
seconds, the update took 54 seconds. But Nucleus sends nothing of a new
`Packages` until it has all of it, so apt then also gives up sooner on a Nucleus
that works, and gets the list from the archive.

**A copy in Nucleus that is older than the archive's stays in use.** While
Nucleus serves a stored `InRelease`, apt does not ask the archive for a newer
one, and a new client does not find the packages that only the newer one lists.
A client that has newer lists already keeps them, without a message. Once
[`maxStale`](#when-an-upstream-fails) is over, Nucleus answers with an error and
apt goes on to the archive. What apt does with a stored `InRelease` that is past
its `Valid-Until` was not tried with such a list, so keep `maxStale` below that
time here too.

## Backup

The commands are for [the compose file](deployment.md). Keep the backup on
another machine and as safe as the secrets in it. Back up:

- `.env`, `nucleus.yaml` and the files that it names and, if you have them,
  `compose.override.yaml` and your certificate files.
- The database, daily and before an upgrade. A dump works while Nucleus runs. It
  names your private artifacts.

  ```sh
  mkdir -m 700 -p ~/backup
  (umask 077 && docker compose exec -T postgres pg_dump -U nucleus -Fc nucleus \
    >~/backup/nucleus-"$(date -Iminutes | tr -d :)".dump)
  ```

  Keep several dumps, since a new one can be of a database that lost something.
- With Caddy's own CA, that CA, once. Without it, every client needs the new
  root certificate after a loss.

  ```sh
  (umask 077 && set -C && docker compose exec -T proxy tar -C /data/caddy -c pki >~/backup/caddy-ca.tar)
  ```

If a command fails, delete the empty or cut file that it leaves.

The dump cannot be replaced: only the database holds which bytes each artifact
had first. What was first seen after the last dump is trusted anew, packages of
apt whose list passed after it are [unchecked](#apt) until it passes again, and
what you accepted since is refused again.

The store is optional: Nucleus fetches a lost file again, as long as the
upstream still has it. If the upstream has deleted or replaced the file, the
cached copy can be the only one left. Nucleus can delete it to make room for
others, so keep a file that you cannot do without somewhere else, such as in a
registry of your own. To keep all of the store, copy it after a dump. The copy
takes as much room as the store:

```sh
(umask 077 && docker compose run --rm --no-deps -T --entrypoint tar nucleus \
  -C /var/lib/nucleus -c blobs >~/backup/nucleus-store-"$(date -Iminutes | tr -d :)".tar)
```

It is of use only with a dump, since its files are named by their digests alone.
The copy is good if `tar` reports nothing but `file changed as we read it` and
`File removed before we read it`, which a running Nucleus causes.

## Restore

On a new machine, put your files into `deploy/` and go through
[Install](deployment.md#install) up to the start: its commands do not replace
them. Correct `PROXY_ADDRESS`, run `chmod 600` on `.env` and, if you have it, on
`compose.override.yaml`, give certificate files back to root, and create the
directory of a store on another disk. With Caddy's own CA, put it back before
the proxy ever starts:

```sh
docker compose run --rm --no-deps -T --entrypoint tar proxy -C /data/caddy -x <~/backup/caddy-ca.tar
```

Then restore the database. This replaces it, but only once the whole dump was
read:

```sh
dump=~/backup/nucleus-2026-12-25T0300+0100.dump
docker compose stop nucleus &&
  docker compose up -d --wait postgres &&
  docker compose exec -T postgres sh -c 'dropdb -U nucleus --if-exists restored &&
    createdb -U nucleus restored && pg_restore -U nucleus -1 -d restored' <"$dump" &&
  docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U nucleus -d postgres \
    -c 'DROP DATABASE IF EXISTS nucleus' -c 'ALTER DATABASE restored RENAME TO nucleus'
```

Go on only if the last line is `ALTER DATABASE`. Otherwise use another dump: on
a new machine, Nucleus would start with an empty database and not say so.

If the store is gone and you have a copy of it, put that back. Go on only if
`tar` reports nothing, since Nucleus forgets every file that is missing:

```sh
store=~/backup/nucleus-store-2026-12-25T0310+0100.tar
docker compose run --rm --no-deps -T --entrypoint tar nucleus -C /var/lib/nucleus -x <"$store"
```

Only if the store is gone and you have no copy, empty the list of its content,
or the start is [refused](#starting-with-an-empty-store):

```sh
docker compose exec postgres psql -X -U nucleus -c 'DELETE FROM cache_entry; DELETE FROM blob;' nucleus
```

Then start. If the store was kept or put back, this deletes the files that the
dump does not know:

```sh
docker compose up -d --build --wait
```

## What survives a crash

Once a client has received the last byte of a download, its content and its
index entry survive a crash of Nucleus, of PostgreSQL or of the machine, power
loss included. This needs disks that honour a flush, and PostgreSQL with `fsync`
and `synchronous_commit` on, which is its default. A crash or a stop loses at
most downloads that were still running; they are fetched again. The first digest
seen for an immutable path is committed before its content is stored, and
neither eviction nor the clean-up at start removes it. Not promised: content
altered in place with the same length is not noticed.

## Starting with an empty store

If the index lists content and none of it is intact in the store directory,
Nucleus refuses to start and deletes nothing. Check first that the volume is
mounted, and that `store.directory` and the database both belong to this
Nucleus. If the volume was only not mounted, the statements below cost the whole
cache: once it is back, Nucleus deletes the files that its index does not know.

If the files are lost and you have a copy of the store, stop Nucleus, put the
copy back as under [Restore](#restore), without touching the database, and start
again. The statements below would make the copy useless.

If there is no copy, or the database was restored without the files, stop
Nucleus, run `BEGIN; DELETE FROM cache_entry; DELETE FROM blob; COMMIT;` in that
database and start again. Never delete from `first_use`.

The same refusal follows a restore when everything that the dump lists has been
evicted since. The files in the store are then unknown to the dump, and the next
start after these statements deletes them.

## Starting with an empty database

If the store directory holds content and no store was ever opened with the
database, Nucleus refuses to start and deletes nothing: the record of which
bytes each artifact had first is probably lost with the old database. Check
first that `store.directory` and the database both belong to this Nucleus.

Then [restore](#restore) the database from a backup. Without the compose file,
restore into a new one: the refused start has already created tables in this
one. Artifacts first seen after the backup was made are trusted anew.

Only if there is no backup, stop Nucleus, delete the directories `blobs` and
`staging` in the store directory and start again. From then on Nucleus trusts
the first bytes it sees for every artifact. With the compose file, this deletes
them:

```sh
docker compose run --rm --no-deps --entrypoint rm nucleus -r /var/lib/nucleus/blobs /var/lib/nucleus/staging
```

Mount the volume before the first start with a new database. A start with an
empty directory counts as the first opening, and files that appear there later
are deleted without a warning.

## When a client gets no file

Nucleus logs a WARN line for a 502, for a 403 (for a deny rule at most one an
hour) and for a 401 to a request with a login. It logs none for a 400, 404,
405, 421 or a 401 to a request without one; Quarkus's access log shows those
(`quarkus.http.access-log.enabled=true`). While an upstream is down, cached
files are still served.

- **A 401 with a line "Refused a request":** the line ends with the reason.
  "unknown password" can also mean that Maven's `NUCLEUS_TOKEN` is not set, or
  that the proxy sent a login of its own. "not one Basic login" is what an
  `_authToken` in `.npmrc` causes: see [npm and pnpm](#npm-and-pnpm).
- **A 401 without a line:** no login arrived. The server in `settings.xml` needs
  the id of the mirror, and the proxy has to pass `Authorization` on. By
  default, Maven asks without a login first, so the access log always shows
  some. For a container image, the name may not begin with the path of the
  `publicUrl` that you meant, so that the repository at the root answered. On a
  host where any image repository needs a token, `/v2/` answers this also to a
  client that wants an open image, and most then ask for the image all the same:
  see [Container images](#container-images).
- **A 403 with a line "Refused a request":** the token works, but the
  repository's `access` does not name it. If the line names a host with `/v2/`,
  no image repository there that needs a token names it. If the line is about
  "the UI", the request came without the proxy's proof: see [The web
  UI](deployment.md#the-web-ui).
- **Any other 403:** a [deny rule](#denying-a-package-or-a-file) names the file
  or its content, or the proxy refused the client, as the one in the Traefik
  example does outside its address range. For a denied file, pip fails with
  `HTTP error 403`; for a denied project, see the next entry.
- **pip `Could not find a version that satisfies the requirement`,** with
  `(from versions: none)`: it got no page of the project, or the page lists no
  file that it can take. pip says the same after a 401, 403, 404, 502 and 503,
  and repeats the last two five times first, so one install can log the same
  line six times. `pip install -vv`, uv or the access log name the status. After
  a 401, pip asks for a user name first, and without a terminal it ends in an
  `EOFError`; with `--no-input` it does not ask.
- **A 400:** the path is not in plain form; the answer says what that means. A
  proxy that decodes or rewrites paths can cause it. One without a text is for a
  query with a broken escape such as `%zz`, or it is the example's Caddy, which
  refuses a malformed `Host`. In a listing of the web UI, the answer can also
  name the parameter `after`: go back to the start of the listing.
- **A 421 for every request:** the proxy does not pass `Host` on, or it sends an
  `X-Forwarded-Port`, `X-Forwarded-Proto` or `X-Forwarded-Ssl` that does not fit
  `publicUrl` or `ui.host`. The example configuration has the lines for nginx.
- **A 404 for a file that exists:** for Maven, Nucleus serves
  `maven-metadata.xml` with its checksum files, and files whose name begins with
  their artifact and version. In a directory that ends in `-SNAPSHOT`, the name
  has date, time and build number in place of `SNAPSHOT`: a file named
  `-SNAPSHOT` itself gets a 404, and so does a signature of a
  `maven-metadata.xml`. For npm, it serves a package's document and the tarballs
  named `<package>-<version>.tgz`, and no package whose name holds anything but
  letters, digits, `.`, `_` and `-`, apart from the `@` and `/` of a scope, as
  some old ones do. A private tarball whose link gets no login can end in a 404
  as well: see [npm and pnpm](#npm-and-pnpm). For PyPI, it serves the pages of
  projects, the files on them and their metadata, and some files are [missing
  from their page](#pip-and-uv) or have [a name that does not give their
  project](#a-proxy-index-of-uv). If every project gets a 404, check that the
  upstream's `url` is the index itself. For NVD, it serves only the yearly
  feeds, the modified feed and their `.meta` files. For p2, see [Eclipse
  p2](#eclipse-p2): an artifact that its directory's `artifacts` document does
  not list is a 404 too. For apt, see [apt](#apt): a list that is asked for by
  its name and that `InRelease` does not name is a 404 too. After a mirror's 404
  it asks no other. Nucleus remembers a 404 for a minute, except that of an apt
  list, and Maven for a day; `mvn -U` asks Nucleus again. It also keeps the page
  of a PyPI project for a minute, so a file that was just added there can be
  missing for about two, and one whose link has just changed can fail as long.
- **A build that does not see a new version or snapshot:** Nucleus asks for a
  `maven-metadata.xml` again only once the repository's `ttl` is over, also with
  `mvn -U`. After that, see [When an upstream fails](#when-an-upstream-fails).
- **A 404 for a container image:** the body names the reason:
  `MANIFEST_UNKNOWN`, `BLOB_UNKNOWN`, or `NAME_UNKNOWN` for a path that Nucleus
  does not serve. It is empty for a HEAD, and if the path does not begin with
  `/v2` and the path of an OCI repository's `publicUrl`.
- **A 502 for a container image with "status 401" or "status 403" in the log,**
  also with "to a request for a token" after it: the registry does not have the
  image, or the login in `credentials` may not read it or no longer works. For
  an image that does not exist, Docker Hub and `quay.io` answer 401, and the
  token service of `ghcr.io` 403. A login that no longer works stops public
  images too. Without `credentials` Nucleus asks for them anonymously, but then
  fetches everything again. See [Container images](#container-images).
- **A 502 for a `maven-metadata.xml` or one of its checksum files:** the log
  says why. See [Security events](#security-events-from-fetching) for a document
  that was refused or has no checksum, and
  [larger than allowed](#when-a-file-is-larger-than-allowed). A line that says
  "not the metadata that was asked for" and names no `RefusedDocumentException`
  means XML whose root is not `metadata`.
- **A 502 for the document of an npm package, each time:** it was refused as
  JSON (see [Security events](#security-events-from-fetching)), it is empty,
  starts with another JSON value than an object or has a second value after it,
  it links a version that Nucleus does not serve (see
  [npm and pnpm](#npm-and-pnpm)), or it is
  [larger than allowed](#when-a-file-is-larger-than-allowed), as the registry
  sends it or with the links of Nucleus. The log line says which. A tarball gets
  the 502 too where Nucleus cannot use the document that it reads for it.
- **A 502 for the page of a PyPI project, each time:** the upstream sends no
  JSON page, as one with only HTML does or one that sends `application/json`, or
  the page was refused as JSON (see
  [Security events](#security-events-from-fetching)), it is empty, starts with
  another JSON value than an object or has a second value after it, its `files`
  is no list of objects, or it is
  [larger than allowed](#when-a-file-is-larger-than-allowed). The log line says
  which. A file and its metadata get the 502 too where Nucleus cannot use the
  page that it reads for them, and where the page has no link to the file that
  Nucleus can fetch, such as one of more than 8 KiB. Once the page is right
  again, that can last a minute more.
- **A 502 for the document of a p2 repository, each time:** it was refused or
  its JAR is damaged (see [Eclipse p2](#eclipse-p2)), or it is [larger than
  allowed](#when-a-file-is-larger-than-allowed). The log line says which. The
  artifacts below that directory that are not stored get a 502 too, if it is the
  `artifacts` document.
- **A 405:** Nucleus accepts no upload and no `npm audit`.
- **A download that breaks off** was most likely refused too: larger files are
  sent while they are checked, and the log then says why. A stop or a restart of
  Nucleus breaks downloads off as well, with or without a line: ask again.
  `Worker thread pool exhaustion` at a stop is such a line, and does not mean a
  shortage of threads. Otherwise, without a line, the proxy or the client ended
  it.
- **A 503 with "No place for a fill":** if the line counts the downloads of your
  proxy's address, name the proxy in `quarkus.http.proxy.trusted-proxies`, since
  all clients without a token share its places. If it counts eight or more of a
  token, its users have taken them all; see "Tokens for clients". If it counts
  16 of one upstream, or 32 in all, mirrors are slow or do not answer, or too
  much is fetched at once. Downloads from PyPI can also be waiting for a
  look-up: see `limits.lookUps`. One uv can take all of a client's places by
  itself: see [pip and uv](#pip-and-uv). The numbers are the defaults of
  `downloads`. Both keys are in [nucleus.example.yaml](nucleus.example.yaml).
- **A 503 without a line:** more than 1024 requests wait or read at once.

## When downloads get a 503 because the store is full

Nucleus logs a WARN line for each such download; its cause says which case it
is. Files already stored are still served.

- **The running downloads leave no room below a quota.** Each holds the room for
  its declared length until it ends, at most two hours. It passes by itself, or
  the quota is too small for what is downloaded at once.
- **Less than 1 GiB of the disk would stay free.** Nucleus removes content only
  to keep to a quota, never because the disk is short. Free the disk of what
  else is on it. Or lower `store.quota` to more than 1 GiB below what `blobs`
  holds and restart: the next download then removes what is above it.
- **The content was evicted before a client could open it.** The store is too
  small for what is asked for at once.

A file that Nucleus cannot delete, such as one in a directory that has another
owner after a restore, stops it from making room: downloads that need room fail,
and a start does too. The error names the file.

## When a file is larger than allowed

A refusal with "larger than allowed" has one of these causes:

- **The file** would take more than a 17th of the smaller quota that applies to
  it, the store's or the repository's. That share keeps the downloads of one
  repository, 16 at most, from holding all the room. With another number in
  `downloads.perUpstream` it is one part in one more than that number. Raise
  that quota: a file of 660 MB needs 11 GiB. The document of an npm package is
  such a file, both as the registry sends it and as Nucleus stores it with its
  own links: the largest found had 79 MB, which needs 2 GiB. The page of a PyPI
  project is one too, as the index sends it and with Nucleus's links: the
  largest found on pypi.org, that of `ddtrace`, had 31 MB, which needs 512 MiB.
  The largest file seen there had 645 MB, which needs 11 GiB. The document of a
  p2 repository is such a file too, both as the upstream sends it and as Nucleus
  packs it. Where the quota admits more, a document, a page or a JSON blob of a
  container image above 256 MiB is refused all the same, as a [security
  event](#security-events-from-fetching) with a text of its own: "A document
  larger than the 268435456 bytes allowed". Such a blob is also refused for a
  single value above 16 MiB: "JSON with a value or white space longer than the
  16777216 bytes allowed". The XML of a p2 repository is refused above 128 MiB,
  in the same way.
- **The HTML page of a PyPI project** has more than 16 MiB, as that of `ddtrace`
  has ([#117](https://github.com/Carpenter-Softworks/Nucleus/issues/117)), or
  one of its texts more than 65,536 characters, or **one file's entry in its
  JSON page** has more than 64 KiB. No quota changes any of these. For a large
  HTML page, use a client that asks for JSON, as pip 25.1.1 and uv do.
- **A checksum file, a signature, the `.meta` of an NVD feed or a `p2.index`**
  has more than 64 KiB, so it is not what its name says. No quota changes that.
  Nucleus also reads an artifact's checksum files to check it, and the `.meta`
  of a feed to check that, and the line then names the artifact or the feed:
  some servers answer with a long web page where a file is missing. Ask the
  mirror for the path with `.sha512`, `.sha256`, `.sha1` and `.md5` added, or
  for the `.meta`.
- **A `maven-metadata.xml`, the manifest of a container image or an
  `InRelease`** has more than 1 MiB. No quota changes that either. The largest
  `maven-metadata.xml` measured on Maven Central had 66 KB, for 1956 versions.
- **A `Packages` of apt** has more than 256 MiB, packed or unpacked, more than
  250,000 packages, or file names of more than 32 Mi characters in all, each
  counted with the path before it, or it needs more than 66 MiB of memory to
  unpack. The line is a [security event](#security-events-from-fetching). No
  quota changes that; the largest measured had 73 MB and 64,755 packages.
- **The answer of a registry's token service** has more than 64 KiB, or a
  registry's challenge (`a WWW-Authenticate field larger than allowed`) more
  than 4096 characters. No quota changes that, and the line names the host.

## One Nucleus per store

Run only one Nucleus on a store directory and on a database. Nucleus holds a
lock on the file `lock` in the store directory while it runs, and a second one
on that directory refuses to start. The lock goes with the process, however it
ends. When Nucleus stops, it breaks off running downloads and frees the lock
once they have ended. If one has not ended after five seconds, the log says
`Downloads did not end within 5000 ms of the stop`, and the lock can stay until
the process has ended. Nothing needs doing then: ending the process is safe, and
a Nucleus that starts before that refuses, as on any store in use. Do not delete
the file while Nucleus runs: a second one would then lock a new file. A file
system without locks cannot hold a store.

Stop the old instance before the new one starts, also for an upgrade; in
Kubernetes, use a Deployment with the strategy `Recreate`. With
[the compose file](deployment.md), `docker compose up -d` stops the old one
first. The new one brings the database up to date before it looks at the lock,
so an instance that overlaps and is refused can already have changed the tables.

Nucleus does not notice a second instance that uses the same database with
another store directory. Each would remove index entries of the other.

## Moving away from Nucleus

Clients use Nucleus through settings of their own, so moving away means to set
those back. Keep Nucleus running until the last step.

1. **Set the clients back.** Remove what names Nucleus, and keep one token for
   step 4 if a repository needs one:
   - Maven: the `<mirror>` and its `<server>` in `settings.xml`.
   - npm and pnpm: `registry`, the login and `audit=false` in `.npmrc`.
   - pip and uv: the index in `pip.conf` or `pyproject.toml`, the
     `[[proxy-index]]` in `uv.toml`, variables such as `PIP_INDEX_URL` and
     `UV_DEFAULT_INDEX`, and the login.
   - dependency-check: `nvdDatafeedUrl` and the login. It then asks NVD's API,
     for which it recommends a key. To stay with the feeds, name NVD's own:
     `https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-{0}.json.gz`.
   - Eclipse p2 and apt: put the upstream's address back in place of
     `publicUrl`, also in project files, and remove apt's login.
   - Container clients: `registry-mirrors`, the `hosts.toml` or the
     `[[registry]]` entry, and the login.
   - Everywhere: the trust in [Caddy's own CA](deployment.md#caddys-own-ca),
     with `PIP_CERT` and `SSL_CERT_FILE`, and firewall rules that let only
     Nucleus reach the upstreams.
2. **Rename images that are named by Nucleus's host,** in Dockerfiles, compose
   files and manifests: `oci.example.org/library/alpine:3` becomes
   `docker.io/library/alpine:3`. A digest stays the same. Clients with Nucleus
   [in the place of a registry](#keeping-a-denied-image-out) use that registry's
   names already.
3. **Take Nucleus out of the lockfiles:**
   - `package-lock.json`, if it has [links to Nucleus](#npm-and-pnpm):
     `npm install --package-lock-only --omit-lockfile-registry-resolved`. It
     keeps the versions and the hashes.
   - `uv.lock`, unless uv wrote it through [a proxy
     index](#a-proxy-index-of-uv): `uv lock --default-index
     https://pypi.org/simple/`. Without the option, uv keeps the links to
     Nucleus if no index is configured. Look at the diff: uv takes another hash
     without a word if the index has other bytes now. A version, a file or a
     hash that changed belongs to step 4.
4. **Find what only Nucleus still has.** Nucleus has no list of it: it does not
   ask again for a file that never changes. So build each project once without
   Nucleus and with empty client caches. If a file is missing, fetch it through
   Nucleus and put it into a registry of your own. A file that the upstream
   replaced shows only where a lockfile or a digest names its checksum. For
   others, compare with the digest in `first_use`.
5. **Stop Nucleus.** If you may come back, make a last [backup](#backup) before.
   `docker compose down` keeps the data. With `--volumes`, it deletes the
   database, the CA of Caddy and the store for good, except a store on
   [another disk](deployment.md#another-disk-for-the-store).
