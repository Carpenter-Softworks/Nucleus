# nucleus

A self-hosted pull-through cache for Maven, PyPI, npm, OCI/Docker, NVD data
feeds, Eclipse p2 and apt, published by Carpenter Softworks under
AGPL-3.0-or-later. Java 25 on Quarkus. It is pre-alpha.

Read `docs/decisions.md` before proposing a design: it records what is
settled and which alternatives were rejected. Record a new load-bearing
decision there, in the same entry format. `make lint` checks the `## ADR-N`
heading, exactly one `**Status:**` of Accepted or Proposed, and that a
`**Premise:**` has a `**Guard:**` naming how it is watched; it does not check
the section layout.

## Modules

- `core` (`nucleus-core`): plain Java. No Quarkus, no Vert.x. The Maven module
  graph is the boundary: `core` does not depend on them, so it cannot use them.
- `app` (`nucleus-app`): the Quarkus application. It depends on `core`.
- `e2e` (`nucleus-e2e`): end-to-end tests with real clients, and no production
  code. It depends on neither module and runs `app/target/quarkus-app` (ADR-32).
- Coordinates: groupId `de.vptr`; Java packages under `de.vptr.nucleus`.
- Parents: a Quarkus module (`app`) inherits devkit's `devkit-quarkus-parent`
  and restates the root's settings, since it inherits nothing from the root.
  The root inherits `devkit-parent`, and every other module inherits the root.
  The Quarkus version is the Quarkus parent's and moves with a devkit bump
  (ADR-1).

## Threading model

Blocking code on virtual threads (`@RunOnVirtualThread`, ADR-10).
`ThreadingModelTest` and `RequestBoundaryTest` check the usual ways around it.
No test checks that Vert.x core is used only where Quarkus REST needs it, and is
called from a virtual thread and awaited, nor that a `RoutingContext` is used
only for what ADR-10 names.

## Store

Only `Space` deletes blobs while nucleus runs, under the lock that excludes
publications, and only `Recovery` at start; `ArchitectureTest` catches the usual
ways to break this. `BlobStore.forget` removes an index entry alone and leaves
its file to `Space`. Entries go before their files.
`BlobStore` applies the deny rules in `find`, `stage` and `publish` (ADR-24).
Any other way to look content up runs the same checks. `find` returns a denied
copy of content that can change, marked `DENIED`: never serve it. Denied content
never claims a first use. Whether content can change follows from its path
alone (ADR-29).
An adapter that lets content through which embeds other content gives the
SHA-256 of that in `UpstreamResponse.embedded`, so that a digest rule reaches
it. A denial can then name that digest.
No production statement may delete from `first_use`. A migration must be able to
run twice, since a crash can lose Flyway's record of it. A test that records
content in the shared test database, or opens a `BlobStore` on it, empties
`cache_entry` and `blob` around itself (`IndexTables`), or a later start in that
run can be refused. If it stores into the configured directory, it deletes those
files too, or every start with a new database is refused.

Fills run on `StoreThreads`, and once the store is open nothing else may write
into it: its lock is freed only once none of these threads is left (ADR-33). A
stop interrupts them. So what an adapter does in `ContentSource.fetch`, and the
body it returns, end soon after an interrupt, with every thread they started,
and not as an exception that would let a stale copy stand in. A format's bean
closes its clients in `@PreDestroy` and does nothing else about the stop.

## Responses

Adapters answer requests for content through `FillResponder`, which adds the
headers against active content (ADR-25). `AccessBoundaryTest` checks this for
cached content only. A header field made from the content's digest, and the body
of a refusal that `FillResponder.send` gives, come from the `Dialect` given to
it: an adapter never hashes content for a header (ADR-35). `Answer` in `core`
decides ranges, conditions and HEAD, and it alone sets the header fields in
`Answer.HEADERS`. Content that is not verified yet is always sent whole; a GET
of it gets an `ETag` that matches nothing later (ADR-20). An adapter passes on
the upstream's content type, or sets its own where the format defines one, and
no other upstream header. It treats every upstream status but 200 as no content,
a 206 included. Closing the body it hands over must not read the rest.

An adapter maps every spelling of a resource that a client can send to one
canonical path, percent-decoded and without a leading slash: deny rules and the
first-use history go by it. Its tests request a denied path in each spelling it
accepts. The package, and where the format allows it the version, are leading
segments of the path, so that one entry in `deniedPaths` covers them, and
`docs/operations.md` shows what the paths of its format look like.
`DeniedPathForms` refuses a rule that it knows to cover no such path and warns
of likely mistakes: a new format, a new kind of path or a wider grammar gets its
check there and a sample in its test. An adapter passes on the SHA-256 that the
format names for exactly these bytes, so that denied content is refused before
it is downloaded, and from one source only, apt's indexes excepted: `Digester`
takes several values of one algorithm as alternatives. Metadata may still list a
denied version. Checksum files of content that can change are never cached:
`FillResponder.sendChecksum` computes them from the stored content (ADR-29).
Maven's metadata passes on no SHA-256, and none of it is sent before it is
stored.

PyPI's page names no `.metadata` without a digest that nucleus knows, and no
file whose name is outside the grammar. A file without such a digest stays on
the page, and the adapter refuses it before the download.

A PyPI file is also answered below `-/files/`, where only its name counts:
`PypiFile` takes the project from it, and the canonical path is
`<project>/<filename>` here too. `FileLinks` writes such a link only if a
request for it leads back to the same file. `FileEntry.link` resolves an
upstream's link, and takes one above 8 KiB for none, since a long one can hold a
thread for minutes.

Where `Accept` chooses between representations, the adapter chooses, and the
representation is the last segment of the canonical path, after a segment `-`
(`lodash/-/full`): each has its own entry, and one entry in `deniedPaths` covers
all. The client's `Accept` never goes upstream. Such a resource is sent with
`Vary: Accept` through the `headers` of `FillResponder.send`; tests check it on
a 200, a 206 and a 304 of each representation (ADR-30).

An adapter that needs a cached document to name another resource reads it with
`FillResponder.read` before `send`, never inside a `ContentSource`. If that
resource never changes, it calls `FillResponder.sendStored` first, so that
stored content needs neither the document nor the upstream. An NVD feed is
cached under its name and the date in its `.meta`, and is never older than that
date (ADR-31). A p2 artifact is cached under its kind, id and version, with the
directory of its repository last, after a segment `-`
(`plugins/org.example.core/1.2.0.v1/-/releases/2026-12`), so that a deny rule
names no directory. Its checksums are those of the stored `artifacts` document
of that directory (ADR-36).

An apt index is cached by its hash, also when it is asked for by name: the name
is looked up in the stored `InRelease`. A `.deb` is cached under its package and
version, with its whole path after a segment `-`. Its SHA-256 comes from the
`Packages` indexes that passed through nucleus (`ListedDigests`), where several
values are alternatives. If no index names one, the digest of its first use
counts. A package with neither is cached under the same path and `/unverified`,
as content that can change, and claims no first use (ADR-38). A 404 of an index
is not remembered, since its name and its hash are two paths upstream and one
entry here. Index patches, and a `Packages` in a compression that nucleus does
not read, are a 404: a client that used them would never ask for the index that
nucleus learns from.

## Configuration

nucleus reads its own settings from one file, named by `nucleus.config.file`;
listener and proxy settings stay in Quarkus's configuration (ADR-6).
`docs/nucleus.example.yaml` is the file's reference and is loaded by a test. The
model and its checks are in `core`'s `config` package. Further keys land with
the code that acts on them. No error or warning quotes a value from the file,
nor an unknown key, since a misplaced secret can become one. There are two
exceptions. Once nucleus has locked its file in `store.directory`, a path below
it may appear in errors, since it is a directory and no secret. A denial names
its rule, which is the start of the requested path or the content's digest.

A URL given to a client is built from the repository's `publicUrl`, never from
the request; redirects need an absolute URL, because JAX-RS resolves a relative
one against the request.

`PathFilter` checks every request path before Quarkus REST matches it, and
endpoints take the path from it. An encoded slash in a request path is refused,
except the one directly after a scope (`@scope%2fname`), which `RequestPath`
decodes for every repository. `RepositoryEndpoint` finds the repository by host
and path, or hands the request to the UI; a new format is added there, and its
bean, a `Repositories`, answers what the path below a repository names. Clients
ask for a repository under `Repository.requestPath`, for OCI `/v2` and then the
path of `publicUrl`. `RepositoryEndpoint` answers `/v2/` itself and asks
`AccessCheck.admits`, which asks for a login if any OCI repository on the host
needs a token. It gives no `Grant`, since that answer names no repository
(ADR-35).

Endpoints only read; one that accepts a write method is an exception named and
justified in `RequestBoundaryTest`. That test catches the usual ways to break
the rules on hosts, paths, methods and routes, not every one: a header read by
hand, a relative redirect or a method parameter named like the path's template
variable, for example, passes. An adapter that rewrites URLs runs the cases of
`LinkRequests.forgedHeaders` against its own endpoint.

## Access

Every repository states in `access` who may read it (ADR-26). An endpoint calls
`AccessCheck` right after it found the repository and before it looks at the
file; `FillResponder` needs the `Grant` that this returns. `AccessBoundaryTest`
fails for an endpoint class that never calls the check, not for a single method
that skips it, and for cache classes used outside the packages `fill` and
`store` of both modules. An endpoint that serves no repository, such as a health
check, is exempted there by name, with the reason. Never log a token, its hash,
or the user name sent with it.

## Web UI

The UI answers on `ui.host` alone (ADR-37). `RepositoryEndpoint` hands its
requests to `UiPages`, which calls `UiCheck` before anything else; `UiResponder`
needs the `UiPass` that this returns. Never log the proof. The UI shows what the
configuration and the index hold, what requests showed of each mirror, the
running downloads and what the start removed, and never sends or links cached
content. SQL stays in `app.store`. The UI reads the index through `Catalog`,
which marks what a deny rule covers and which nothing else outside `app.store`
uses; `AccessBoundaryTest` checks these. What the index holds came from an
upstream or a client: show it as text, and link a name only if `RequestPath`
gives the link back unchanged. Pages have no script and no inline style, and
nothing switches off Qute's escaping. The tests miss some ways to do so, such as
a template parsed from a string. No file goes under `META-INF/resources` and no
code defines a route: both would skip `HostFilter`. `UiIT` looks for such files
in the packaged application. An extension can bring a route of its own, which
nothing checks: look for one before you add an extension.

A mirror's line says only what a request showed: that an answer began (a refused
login or a missing file included, a refusal by a registry's token service not),
or that the request failed before, for whatever reason. What goes wrong with a
body later is not in it. A text shown from an exception names hosts and nothing
else of a URL, and is cut.

## Upstream fetches

Every request to an upstream goes through `UpstreamClient` in `core`'s
`upstream` package, never another HTTP client or a socket (ADR-21).
`UpstreamFenceTest` catches the usual ways around it, not every one. An adapter
asks through `Mirrors`, which goes on to the next mirror only after an
`UpstreamUnavailableException`, and whose identity, made from the first mirror
alone, is the upstream in every cache key (ADR-25). Exception messages name
hosts, never a path, a query, a header or the HTTP library's own text. An
adapter whose registry asks for a Bearer token uses `Mirror.getForScope` and
names the least scope itself, never the challenge's. A token service's status
never becomes a `FillException`.

An adapter passes `UpstreamUnavailableException` and `BrokenBodyException` on
unwrapped, since their type is what permits a stale copy (ADR-23). Where content
can change, what came with a 200 and is not served is refused with a
`RefusedContentException` or a subtype, whose type permits one too; never a
status, a refused URL or anything of a token service. An adapter reports a 404
or 410 of the first mirror with `FillException.notFound` and one of a later
mirror with `notFoundAtFallback`; `UpstreamResponse.notFound` chooses. An apt
index is always the latter, so that nothing is remembered. The message for any
other status names the status. `UpstreamResponse.requireContent` reports the
statuses this way for every adapter. It names a later mirror that sent content
which can change in `UpstreamResponse.laterMirror`, for the log. A body that it
reads whole inside `fetch`, as Maven's metadata, it allows at most
`UpstreamClient.SMALL_BODY` bytes: the fill cannot give such a read up, and a
body of that size gets a minute. Only the document that names a file, npm's and
PyPI's, may be as large as the repository's largest file; it is read as a
stream, and nothing checks the fill's time limit meanwhile (#101). For a file,
PyPI's page of up to 16 MiB, or up to `limits.pypiPages` where that is less, is
read whole instead, by `RecentPages`, which keeps it for a minute, with its
mirror, its URL and `fromOrigin`. Take a file's link and all its digests from
one such page, and never log one. To share one request among threads, use
`SharedFetch`. A fill takes everything of one resource from one mirror; a link
in that mirror's document is fetched with `Mirror.get`, under the client's rules
for the address, and with the login only if the mirror's own host sent that
document (`UpstreamAnswer.fromOrigin`) and the link lies below the mirror's URL
or one of its `credentialPaths` (ADR-30). Where a format allows relative links,
as PyPI does, they are resolved against the URL that answered,
`UpstreamAnswer.url`.

## Parsing

XML, JSON, ZIP, GZIP and XZ from an upstream are read only with the readers of
`core`'s `parse` package, which have limits (ADR-28). `ParserFenceTest` catches
the usual ways around them, not every one. A further format or compression gets
its reader there, with a limit on the unpacked bytes and tests at each limit; a
writer is made there too, since the fence bans Jackson's factories everywhere
else. Parse only what has to be read or rewritten; everything else is passed on
byte for byte. JSON is rewritten with `RewrittenJson`, and one object is read
with `JsonObjects`. HTML is only written, with `HtmlWriter`, and never read; it
is held in memory and has a limit of its own. An archive whose content was read
is never passed on, since a client can find entries in it that the reader did
not see: read the one entry with `UnpackedEntry` and pack it anew with
`PackedEntry`. Maven's metadata is read only to see that it is whole, and an
image's manifest also to see that it has no member `urls` and no member `data`
other than the empty object or the image's own configuration: a client would use
both past the cache (ADR-35). An image's blobs, while they are passed on, and an
embedded configuration are read with `InspectedJson`, since a client can take
either for a manifest: by place (ADR-35). What begins like a JSON object there
and cannot be read is refused. A blob that can begin one declares no length, so
that none of it is sent before it is verified: a client can put a manifest
together from two answers. Use nothing from a document or an archive until its
end was reached without an exception. `Parsers.xml` returns only after the end
of the document and refuses one only with a `RefusedDocumentException`, which
names the reason and is logged as a security event. The parser of `Parsers.json`
refuses with the same exception, at the call that runs into it. Both pass an
exception of the stream on as it is. Look at the token before asking it for a
value: `getIntValue` and its siblings refuse a token of another type, and a
number too large for theirs, as JSON that is not well-formed, and `getValueAs…`
gives a fallback without a word. The libraries' own exceptions can quote the
document, those of Jackson's writer, Jackson's unchecked ones and those of the
JDK's ZIP reader included: never log their messages or pass them on.

A rewritten document is written with `Parsers.jsonWriter`, or with
`RewrittenXml` for XML, while the fill reads it, without a declared length and
without the upstream's digests, and it fails before it gives out more than the
repository's largest file. `PackedEntry` takes that limit; `RewrittenXml` alone
has only those of the package. Rewrite by the place in the document, at every
occurrence, since clients take the last of two equal names. Links in it are
built from `publicUrl`; `docs/operations.md` says what to do when that changes.
p2's documents are the exception to rewriting by the place: rewrite them by the
element's name at any depth, since p2's parser loses its place inside a
`<child>`, and refuse names with a prefix, which it ignores.

A document of any size that is parsed on a request's thread, with the
`FillResponder.read` that takes a reading, or from memory, as PyPI's pages are,
keeps a processor busy: read it in one of the `ParsePlaces`, as
`P2Repository.listed` does. All formats share the one instance, which
`FillProducer` makes: `ArchitectureTest` checks that nothing else makes one, and
`P2EndpointTest` that it is one. apt's `Packages` are read so, with
`PackagesReader`. An `InRelease`, of at most 1 MiB, needs no place.

## Deployment

`deploy/` holds the single-node baseline (ADR-27): the image, the compose file
and the configuration of Caddy, an example of the TLS proxy that nucleus needs.
`ui.caddy` is that proxy's site for the web UI, off until an operator mounts it
(ADR-37). No gate of a pull request builds or starts any of it, and most of its
settings fail without a message when they are lost, those that make nucleus
believe only its proxy included. After a change there, a new digest included,
and after a devkit bump, which can change what those mean, start it as under
"Upgrade" in `docs/deployment.md`, run the checks there and report their output.
The checks of the UI need it on: turn it on as "The web UI" there says, with
values made for the run. Only the proxy publishes a port, and only it and
nucleus join `front`.

`deploy/checks/` checks what the proxy does with content, in a stack of its own
("Check content through the proxy" in `docs/deployment.md`). Run it then too and
report its output: `baseline` has to pass, and in `encode` the checks `wrong`
and `short` have to fail, or those two notice nothing. Its upstream is
`Upstream.java`, which the host compiles and the nucleus image runs, so that it
adds no image to keep current. No gate of a pull request compiles or lints these
files: `up.sh` compiles with `-Werror`, and `shellcheck` on the scripts is run
by hand.

The image takes `app/target/quarkus-app` as the last build left it. PostgreSQL's
digest is also in `application.properties` and `e2e/compose.images.yaml`, and
the JRE's in the latter and in `e2e/p2-director/Dockerfile`: change them
together, which `ImagesTest` checks. The digest of Maven 3.9 is also in
`e2e/tycho/Dockerfile`, which it checks too. A security release of JDK 25 moves
`deploy/Dockerfile`, `e2e/compose.images.yaml`, `e2e/p2-director/Dockerfile` and
`.github/download_jdk.sh`, which has a checksum for each platform.

A signed tag starts `.github/workflows/release.yml`, which tests the build,
pushes its image for `linux/amd64` and `linux/arm64` and drafts the release
(ADR-39). The tag is `X.Y.Z`, or `X.Y.ZrcN` or `X.Y.Z-rcN` for a prerelease;
`make tag` also makes `vX.Y.Z`, which starts nothing. The workflow takes only a
signature by a key that is registered with GitHub as a signing key, and only a
commit on `main` whose `gates` have passed. No Maven run but `make closure`
belongs in its job `build`, whose checksum `publish` goes by. Making the tag
(`make tag`) and publishing the draft are the operator's acts, never an agent's.
`make audit` comes before the tag (see "Gates").
No pull request runs that workflow: after a change to it, a newer BuildKit
included, try its shell steps by hand and say which were not tried. The image is
built without an emulator, so `deploy/Dockerfile` has a `RUN` only in its first
stage, which `ImagesTest` checks.

## End-to-end tests

`make e2e` runs real clients against nucleus in containers (ADR-32). It builds
the application first; CI runs `make -o install e2e` right after `make test`,
which built it. nucleus, PostgreSQL, the upstream and the clients share one
network without a way out. `IsolatedNetwork` makes it, and `IsolationIT` proves
that such a network has none: do not weaken it, and do not publish ports or
expose host ports. The tests reach a container only through exec, logs, file
copies and a pause. Copy files in, never mount them. A client that follows links
built from `publicUrl`, and every client for images, reaches nucleus through
`Registry`, which ends TLS and changes nothing.

Every image is in `e2e/compose.images.yaml`, and code gets it from `Images`.
Only `make e2e-images` pulls. It also builds the images whose service has a
`build`, from an image of the list and a download pinned by its SHA-256, or, for
Tycho's plugins, by version (ADR-32). The first segment of a path tells the
upstream how to behave: a new failure is a new `Behaviour`, except an upstream
that answers nothing at all, which is `Upstream.whilePaused`. A test of a
refused download shows that the client got a 200 that was cut off, not a 502.

No client is privileged or gets a capability, a device or a security option:
`OciIT` checks its own. So a docker pull ends with a refusal to unpack, and
`ImageClient.pulled` says what a good one looks like. The upstream answers a
path that begins with `/v2/` as the registry itself, so a request there went
past nucleus.

## Gates

- Run `make hooks` once per clone and after each devkit bump.
- `make check`: verifies the toolchain (JDK 25 and the devkit pin) and reports
  outdated version pins.
- `make lint`: repository gates (`devkitw`, pins, decisions log, secrets,
  Markdown), then the Java gates (Error Prone and NullAway, Spotless,
  Checkstyle, SpotBugs, and the rest of devkit's set).
- `make test`: tests, with JaCoCo requiring 100% line and 100% branch coverage,
  plus the Java gates of `make lint`, so `make lint-repo test` covers all of
  `make lint`. It also runs `app`'s integration tests (`*IT`), which start the
  packaged application, the only place in `make test` where `%prod` settings
  apply. It needs a running Docker daemon: `app`'s tests start PostgreSQL
  through Quarkus Dev Services.
- `make closure`: builds the application and fails on an artifact whose SHA-256
  is neither in devkit's list nor in `.mvn/checksums.sha256` (ADR-14). CI runs
  it; `make gate` and the push hook do not. After a dependency changed, a devkit
  bump included, run `make closure-record` and read the diff for artifacts that
  the change does not explain. It fails on a known path with another hash: that
  is an alarm, not an update. What it prints says what to do. No gate lints
  `scripts/closure.sh`: run `shellcheck` on it by hand, and
  `REVISION=0.1.0 make closure`, which only a release does otherwise.
- `make audit`: checks the Maven dependencies, except those of the tests,
  against OSV and the NVD. Before each release it has to pass on the commit that
  gets the tag, so run it again after a fix or an accepted finding has landed.
  No workflow or hook runs it: it needs `NVD_API_KEY` (environment or
  `.env.build`), and between releases Dependabot reports what GitHub's advisory
  database has about `main`, from the graph that
  `.github/workflows/dependency-graph.yml` submits. What only the NVD has waits
  for the next audit. A finding of OSV is accepted in `devkit.toml`, any other
  in `dependency-check-suppression.xml`.
- `make e2e`: the end-to-end tests, which `make gate` and the push hook leave
  out and CI runs. Run it after a change to how content is fetched or sent. It
  builds the application, pulls missing images and builds its own first, and
  needs Docker Engine 28 with Compose. `make coverage` does not run these tests.
- CodeQL runs by GitHub's default setup, not by a workflow here: on `main`,
  every week and on pull requests, except those from forks. It blocks no merge.
  On a pull request it reports only alerts on changed lines, so one that the
  change causes elsewhere first shows on `main`. What it takes for untrusted is
  named in `.github/codeql/extensions/nucleus-java/models/untrusted.yml`: a new
  way in for a request, an upstream's answer or stored content gets a row there,
  and `CodeqlModelsTest` checks that the methods exist. Only the operator
  dismisses an alert. An alert stands for the line where the data ends up, not
  for each way there, so a dismissed one hides later ways too: after a change to
  what its reason names, look at it again.
- `make format` fixes Markdown and Java formatting.
- Run the Maven build through `make`, which uses devkit's pinned Maven.

The ArchUnit tests, which use `Fence`, read the production classes of both
modules. Each rule is proven against a fixture that breaks it, and a new rule
needs one too. Do not weaken a rule to make a test pass; change the code.

100% coverage means every decision point in the project's own code is
exercised. It does not mean exception paths in general are tested, nor that
behaviour inside a library is: failure and concurrency behaviour needs
behavioural tests of its own. See the coverage entry in `docs/decisions.md`.

devkit fails the build on a module that has classes but no execution data;
`package-info` and `module-info` do not count. Every module with production
classes needs at least one unit test that runs under `make test`: integration
tests alone do not count.

## Rules

- devkit is pinned in `devkit.toml`. Never edit `devkitw`; a bump copies the new
  one in (`make lint` verifies it). The GitHub mirror (`mirror` in
  `devkit.toml`) must carry the new signed tag before CI can fetch it. A bump
  also checks that `junit.version` and `httpclient5.version` in the root pom
  match the versions the Quarkus BOM manages, that `jackson-core.version` there
  is the version `app` gets (`jackson.version` in devkit's Quarkus parent, which
  can be ahead of the BOM), that the tag in
  `app/src/test/resources/testcontainers.properties` is the one Testcontainers
  asks for (`ImagesTest` holds `e2e` to the same image), and that
  `testcontainers.version` in `e2e/pom.xml` is the version the Quarkus BOM
  manages. It checks that the BOM still does not manage `xz`, and once devkit's
  license list has `0BSD`, it drops the poms' own entries for it. A bump to the
  next Quarkus LTS line also works through Quarkus's migration guide (ADR-1).
  Renovate (`renovate.json`) proposes each bump as one pull request moving
  `devkit.toml` and both parent versions; copying the new `devkitw`, the upgrade
  steps in `.devkit/README.md`, `make closure-record`, these checks and those of
  the deployment (see "Deployment") stay by hand on that pull request.
- Renovate also proposes newer images, Tycho and the Equinox starter kit; its
  rules and their reasons are in `renovate.json`. A pin in a new kind of file
  needs a rule there, or nothing reports it. By hand on such a pull request
  stay: for PostgreSQL, the JRE and Caddy, the checks of the deployment; for the
  JRE, `.github/download_jdk.sh` after a check of the new files' signatures; for
  the kit, the URL and the checksum in `e2e/p2-director/Dockerfile`; for Debian
  with another apt, `AptIT` and ADR-32; and for a client, what the guard of its
  format's ADR asks for.
- A bump of the dependency submission action in
  `.github/workflows/dependency-graph.yml` checks which goal and version of the
  graph plugin the action runs, moves them in `scripts/closure.sh` too and
  records the closure again. Only the run on `main` shows a mismatch.
- Work lands on `main` only through a branch and a pull request.
- A fix for a failing gate fixes the cause. Do not suppress a finding without
  a recorded reason next to the suppression.
- Never commit secrets, and never log credentials.
