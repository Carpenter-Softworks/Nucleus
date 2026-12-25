# nucleus

A self-hosted pull-through cache for Maven, PyPI, npm, OCI/Docker, NVD data
feeds and Eclipse p2, published by Carpenter Softworks under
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
- Coordinates: groupId `de.vptr`; Java packages under `de.vptr.nucleus`.
- Parents: a Quarkus module (`app`) inherits devkit's `devkit-quarkus-parent`
  and restates the root's settings, since it inherits nothing from the root.
  The root inherits `devkit-parent`, and every other module inherits the root.
  The Quarkus version is the Quarkus parent's and moves with a devkit bump
  (ADR-1).

## Threading model

Blocking code on virtual threads (`@RunOnVirtualThread`).
`app/src/test/java/de/vptr/nucleus/app/ThreadingModelTest.java` enforces one
thing: production classes in `de.vptr.nucleus..` must not depend on
`io.smallrye.mutiny..` or `io.vertx.mutiny..`. It is itself proven against a
deliberate violation (`MutinyViaVarFixture`). Do not weaken the rule to make a
test pass; change the code.

The test does not check these rules yet (#42 tracks widening the fence): no
reactive return types and no `@NonBlocking`; Vert.x core only where Quarkus
REST needs it, called from a virtual thread and awaited; of vertx-web only
`RoutingContext`, for what ADR-10 names, and no routes; of Netty only `Unpooled`
in `FillResponder`, to send a buffer without a copy.

## Store

Only `Space` deletes blobs while nucleus runs, under the lock that excludes
publications, and only `Recovery` does at start. Entries go before their files.
No production statement may delete from `first_use`. A migration must be able to
run twice, since a crash can lose Flyway's record of it. A test that records
content in the shared test database, or opens a `BlobStore` on it, empties
`cache_entry` and `blob` around itself (`IndexTables`), or a later start in that
run can be refused.

## Responses

Adapters answer requests for content through `FillResponder`, which adds the
headers against active content (ADR-25). `AccessBoundaryTest` checks this for
cached content only. `Answer` in `core` decides ranges, conditions and HEAD, and
it alone sets the header fields in `Answer.HEADERS`. Content that is not
verified yet is always sent whole; a GET of it gets an `ETag` that matches
nothing later (ADR-20). An adapter passes on the upstream's content type, or
sets its own where the format defines one, and no other upstream header. It
treats every upstream status but 200 as no content, a 206 included. Closing the
body it hands over must not read the rest.

## Configuration

nucleus reads its own settings from one file, named by `nucleus.config.file`;
listener and proxy settings stay in Quarkus's configuration (ADR-6).
`docs/nucleus.example.yaml` is the file's reference and is loaded by a test. The
model and its checks are in `core`'s `config` package. Further keys land with
the code that acts on them. No error quotes a value from the file, nor an
unknown key, since a misplaced secret can become one. The one exception is
`store.directory` once nucleus has locked its file there: a path below it may
then appear in errors, since it is a directory and no secret.

A URL given to a client is built from the repository's `publicUrl`, never from
the request; redirects need an absolute URL, because JAX-RS resolves a relative
one against the request.

`PathFilter` checks every request path before Quarkus REST matches it, and
endpoints take the path from it. `RepositoryEndpoint` finds the repository by
host and path; a new format is added there.

Endpoints only read; one that accepts a write method is an exception named and
justified in `RequestBoundaryTest`. That test catches the usual ways to break
the rules on hosts, paths and methods, not every one: a header read by hand, a
relative redirect, a Vert.x route or a method parameter named like the path's
template variable, for example, passes. An adapter that rewrites URLs runs the
cases of `LinkRequests.forgedHeaders` against its own endpoint.

## Access

Every repository states in `access` who may read it (ADR-26). An endpoint calls
`AccessCheck` right after it found the repository and before it looks at the
file; `FillResponder` needs the `Grant` that this returns. `AccessBoundaryTest`
fails for an endpoint class that never calls the check, not for a single method
that skips it, and for cache classes used outside `app.fill` and `app.store`. An
endpoint that serves no repository, such as a health check, is exempted there by
name, with the reason. Never log a token, its hash, or the user name sent with
it.

## Upstream fetches

Every request to an upstream goes through `UpstreamClient` in `core`'s
`upstream` package, never another HTTP client or a socket (ADR-21). No test
checks this yet. An adapter asks through `Mirrors`, which goes on to the next
mirror only after an `UpstreamUnavailableException`, and whose identity, made
from the first mirror alone, is the upstream in every cache key (ADR-25).
Exception messages name hosts, never a path, a query, a header or the HTTP
library's own text.

## Gates

- Run `make hooks` once per clone and after each devkit bump.
- `make check`: verifies the toolchain (JDK 25 and the devkit pin) and reports
  outdated version pins.
- `make lint`: repository gates (`devkitw`, pins, decisions log, secrets,
  Markdown), then the Java gates (Error Prone and NullAway, Spotless,
  Checkstyle, SpotBugs, and the rest of devkit's set).
- `make test`: tests, with JaCoCo requiring 100% line and 100% branch coverage,
  plus the Java gates of `make lint`, so `make lint-repo test` covers all of
  `make lint`. It skips integration tests (`*IT`); only `make coverage` runs
  them, and CI runs `make test`. It needs a running Docker daemon: `app`'s tests
  start PostgreSQL through Quarkus Dev Services.
- `make format` fixes Markdown and Java formatting.
- Run the Maven build through `make`, which uses devkit's pinned Maven.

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
  also checks that `junit.version` in the root pom matches the JUnit the Quarkus
  BOM manages, that `httpclient5.version` there matches its HttpClient 5, and
  that the tag in `app/src/test/resources/testcontainers.properties` is the one
  Testcontainers asks for. Renovate (`renovate.json`) proposes each bump as one
  pull request moving `devkit.toml` and both parent versions; copying the new
  `devkitw`, the upgrade steps in `.devkit/README.md` and the three checks stay
  by hand on that pull request.
- Work lands on `main` only through a branch and a pull request.
- A fix for a failing gate fixes the cause. Do not suppress a finding without
  a recorded reason next to the suppression.
- Never commit secrets, and never log credentials.
