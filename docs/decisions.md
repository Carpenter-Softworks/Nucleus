# Decisions

Each entry records one decision: the context, the decision, the alternatives
rejected and why, and the consequences. `make lint` checks each entry's
`## ADR-N` heading, that it has exactly one `**Status:**` (Accepted or
Proposed), and that a `**Premise:**` has a `**Guard:**` naming how it is
watched; it does not check the section layout.
Measurements cited as "the spike" are the results of a throwaway prototype,
posted as an [issue #1
comment](https://github.com/Carpenter-Softworks/Nucleus/issues/1#issuecomment-6390447321).

## ADR-1: Java 25 on the JVM with Quarkus

**Status:** Accepted
**Date:** 2026-10-24 (Quarkus from devkit's Quarkus parent: 2026-11-28; access
without its security extensions: 2026-12-25; how Quarkus updates arrive:
2026-12-29)

Context: the product is a long-running single-node streaming proxy. It moves
multi-GB blobs, answers Range and HEAD requests, and parses untrusted XML, JSON
and archives from the internet while fetching from outbound URLs that an
attacker may try to steer. Startup time and memory matter little; correctness
and supply-chain safety matter most. The project is developed with heavy LLM
assistance behind strict gates, up to 100% line and branch coverage, so a
language is only as good as the gates that exist for it.

Decision: Java 25 on the JVM, with Quarkus for HTTP and database
access. devkit's Java gates (Error Prone with NullAway, SpotBugs, PMD,
Checkstyle, JaCoCo branch coverage, a license allowlist, plugin checksums)
already exist and apply as they are, with one limit: the checksums cover only
the artifacts devkit lists at its pinned versions (`quarkus-maven-plugin` and
the Quarkus BOM among them), not the rest of the project's dependency graph.
The deployment modules of a Quarkus extension devkit does not list run in
Maven's JVM during the Quarkus build and could defeat even that, so CI checks
them against a list of the project's own
([ADR-14](#adr-14-dependency-closure-verified-by-checksum-in-ci-and-release-builds)).
Virtual threads let straightforward blocking code scale
([ADR-10](#adr-10-the-threading-model-blocking-code-on-virtual-threads)).
Quarkus's security extensions are used only where that decision allows them;
Nucleus checks its clients itself
([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)).

Rejected:

- **C++.** Modern C++ removes most leaks and double frees, but not dangling
  views and iterators, use-after-move, data races or signed-overflow undefined
  behaviour. A parser of attacker-controlled input is where those bugs live,
  and a test shows the presence of a bug, never its absence. Memory safety
  would depend on sanitizer builds and continuous fuzzing; the JVM gives it by
  default, in the project's own code, short of JNI, `Unsafe` or the
  foreign-function API, which a gate can ban (#43). Dependencies already ship
  native code: `quarkus-rest` brings `brotli4j`'s native-linux-x86_64 library.
- **Rust.** Memory safety and data-race freedom are by construction, but
  branch coverage was an unstable, nightly-only feature in its coverage tooling
  when this was decided, devkit has no Rust support, and cancelling async work
  halfway through a cache write is easy to get wrong.
- **Go.** The best fit for the domain (the container ecosystem and its HTTP
  library), but `go test -cover` measures statements rather than branches, so a
  100% branch target needs third-party tooling, and devkit has no Go support.
- **Python.** Workable, and devkit gates it fully. It loses on Java's tooling
  and runtime guarantees rather than on a defect: a streaming proxy needs the
  async-versus-blocking discipline that Python makes the author's problem, and
  type checking is weakest at exactly the protocol boundaries.
- **A native image** is not a design driver: JaCoCo measures the JVM run, and a
  native build needs its own test pass. It can be revisited later.

Consequences: the Quarkus platform follows its latest LTS line, not the newest
stable release. Its version is the one devkit's Quarkus parent pins, so it moves
with a devkit bump, and `make check` does not report it. The next LTS line
arrives the same way, and the pull request of that bump also works through
Quarkus's migration guide. A security fix that devkit has not released yet comes
as a patch release of devkit, never through `-Dquarkus.platform.version`, which
no file here would record and devkit's checksums would not cover. A deployment
needs a JVM. A single static binary for tiny hardware is not a goal; that need
would reopen this decision toward Go.

## ADR-2: Build rather than adopt or stitch together existing tools

**Status:** Accepted
**Date:** 2026-10-24

Context: the motivation is Sonatype Nexus Community Edition's usage caps
(components and requests per day) and its closed-source, vendor-controlled free
tier. Alternatives were surveyed on 2026-10-24: Nexus CE, the open-source Nexus
core, Pulp, Artipie, Repsy, ProGet Free, Gitea and Forgejo (no proxy
registries), and a combination of single-format tools (Reposilite for Maven,
devpi or proxpi for PyPI, Verdaccio for npm, zot for OCI, a feed downloader for
NVD, nginx for p2).

Decision: build Nucleus. Existing tools cover five of the six formats between
them, but:

- **No open-source tool proxies p2.** Nexus's closed binary is the only proxy
  anywhere, and it proxies only.
- **None offers the security layer** that is the point of the project: a
  record of which bytes an artifact had that survives eviction, no complete
  file reaching a client before it is verified
  ([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)),
  per-upstream SSRF and token-origin rules, operator deny rules, one audit
  trail. Adding that in front of the combined tools means writing a policy
  proxy that understands all six protocols, which is most of this project.
- **The gates cover code the project owns.** A combined setup is several
  foreign codebases with separate runtimes, configuration and auth models, and
  separate vulnerability streams.
- **Free tiers a vendor controls** (Nexus CE, ProGet Free) are the risk being
  escaped.

Rejected:

- **Nexus CE and ProGet Free:** the vendor sets the tier's terms.
- **Nexus core:** Maven, raw and apt only; its npm, PyPI and Docker support and
  its PostgreSQL support are CE-only.
- **Pulp:** several services plus PostgreSQL, configured over a REST API, no p2
  or NVD, and usage analytics on by default.
- **Artipie:** dormant (last release 2024-04), which rules it out for a
  security-first tool.
- **Repsy:** hosted repositories only, not a pull-through cache.
- **Embedding the CNCF Distribution registry or zot for OCI:** separate file
  store and garbage collection, separate auth, and a Go binary outside the
  gates. The risk it would address, an LLM reimplementing the protocol, is
  better handled with real clients and the conformance suite; the pull-only
  part of the protocol is small.

Consequences: the project is ambitious for a single maintainer. Existing tools
stay useful as a stopgap, as precedents to borrow (Reposilite's group
allow/block lists, zot's prefix mapping per upstream) and as reference
behaviour for differential tests.

**Premise:** the survey of 2026-10-24 found no open-source p2 proxy and no tool
offering the security layer above, and found Nexus CE's p2 support to be
proxy-only.
**Guard:** watcher: before relying on this entry to reject an adoption
proposal, re-check whether an open-source p2 proxy exists and whether any tool
now covers the security layer; if either does, reopen this decision.

## ADR-3: A repository of its own, published under Carpenter Softworks

**Status:** Accepted
**Date:** 2026-10-24

Context: Nucleus is an open-source product, published on GitHub by Carpenter
Softworks. An existing multi-package Python repository, with its own release
and gate setup, could in principle have hosted it.

Decision: Nucleus lives in its own repository, with its own license decision
([ADR-4](#adr-4-agpl-30-or-later)) and its own conventions, restated here as
the project's own rather than inherited.

Rejected:

- **Joining that Python repository.** devkit gives a project `common.mk` and
  exactly one language file, and that repository already uses the Python one,
  so a Java module cannot join it under devkit. Even for a Python
  implementation, that repository releases all its packages under one shared
  version, so every registry fix would re-release unrelated tools and the other
  way round, and the code it could share is small next to the registry's main
  job, serving artifacts.

Consequences: branding comes from the organisation and the issue and mirror
setup, not from a shared repository. The name `nucleus` and the coordinates in
[ADR-8](#adr-8-maven-coordinates-and-java-packages) were chosen for the
repository. The name collides with an unrelated Java persistence library
(groupId `org.datanucleus`) and a security vendor, which the `de.vptr`
coordinates and the organisation prefix mitigate for artifacts but not for a
bare image name; that is a known cost.

## ADR-4: AGPL-3.0-or-later

**Status:** Accepted
**Date:** 2026-10-24 (AGPL); 2026-11-26 ("or later")

Context: Nucleus is a network service that the maintainer wants to publish
openly, with a single copyright holder.

Decision: AGPL-3.0-or-later. The `LICENSE` file holds the unmodified GNU AGPL
v3 text; "or later" is stated in the README and the POM license metadata.

Alternatives: no other license was weighed; AGPL is the license that fits a
network server. "Or later" over "only" is the maintainer's choice, with no
further rationale recorded.

Consequences: future versions can be relicensed
([ADR-15](#adr-15-future-versions-can-be-relicensed)); only past releases stay
AGPL, so the license alone does not remove the rug-pull worry operators have
with single-maintainer projects. What is structurally credible
is the product category: a pull-through cache has almost no lock-in, because
everything in it can be fetched again from upstream and clients reach it
through their ordinary mirror settings.

## ADR-5: Pull-through only

**Status:** Accepted
**Date:** 2026-10-24

Context: Nexus-class products also host a team's own packages. A homelab or
small team can host those in a general package registry such as Gitea.

Decision: Nucleus is a pull-through cache only. Hosted repositories (publish,
upload, deploy) are out of scope, tracked as issue #38 with what would bring
them back in scope. Full offline mirroring is a different product and is
likewise not built (#40).

Rejected: hosted repositories in the first version, which would add OCI
chunked push, npm publish, twine upload, Maven deploy and most of the write-side
authentication surface.

Consequences: clients only send GET and HEAD, and the only writes are cache
fills the server starts itself. Everything cached can be re-fetched, which is
what allows configuration to be a read-only file
([ADR-6](#adr-6-configuration-as-a-read-only-file-postgresql-for-the-cache-index)).
Eviction and disk quotas are therefore part of the first version: without a
component cap, disk is the only limit and Docker layers fill it fastest. Serving
stale content during an upstream outage is a core property. Where one URL must
serve both a hosted registry and public packages, that needs a group repository
with namespace routing, a security feature rather than an option.

## ADR-6: Configuration as a read-only file; PostgreSQL for the cache index

**Status:** Accepted
**Date:** 2026-10-24 (the file's format, `publicUrl` and the trusted proxies:
2026-12-23)

Context: because everything cached can be re-fetched
([ADR-5](#adr-5-pull-through-only)), no durable state needs to be authored
through the application.

Decision: configuration lives in a file mounted read-only. The cache index
(what is stored, access times for eviction, the record of which bytes an
artifact had) lives in PostgreSQL. Blob
files are stored on disk under their digest and renamed into place atomically
after verification.

Rejected:

- **Configuration in the database,** edited over HTTP: it would make an HTTP
  endpoint able to change configuration. With a file, none can, and the web UI
  shrinks to read-only status and browsing.
- **An embedded index (H2, SQLite, or a homegrown file-based index):** each
  brings a cost, such as SQLite's JDBC driver shipping native code. The
  baseline already ships native code through `quarkus-rest` (`brotli4j`), so
  this reason weighs adding native code to the storage path, not keeping the
  process free of it. Embedded wins only if a single-container deployment
  matters for adoption; that is
  recorded as out of scope (#39), to be measured before it is reopened.
- **JSON with comments** instead of YAML: it needs a tree reader of its own.
- **Quarkus's own YAML configuration:** environment variables could override the
  file.

Consequences: PostgreSQL is a deployment requirement. Eviction queries are plain
SQL. The trusted reverse proxy
([ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy))
and the public base URL are configuration, never taken from a request. The base
URL is set per repository (`publicUrl`), because each format can have its own
hostname, and the accepted `Host` values follow from it and from the host of the
web UI ([ADR-37](#adr-37-the-web-ui-behind-a-login-that-the-proxy-proves)).
Listener and proxy settings are the exception to the one file: they stay in
Quarkus's configuration, trusted proxies in
`quarkus.http.proxy.trusted-proxies`, because Quarkus is what evaluates
forwarding headers, and no link depends on one.

## ADR-7: Qute and vanilla JavaScript instead of Vaadin

**Status:** Accepted
**Date:** 2026-10-24

Context: the web UI is read-only status and browsing, off the critical path of
a security product.

Decision: server-side Qute templates with vanilla JavaScript, under a strict
Content-Security-Policy with no inline scripts.

Rejected: Vaadin. It brings an npm and Vite toolchain, with its own dependency
pins to manage, into a product whose UI does not justify that supply-chain
surface.

Consequences: no frontend package manager in the project. Cached HTML or SVG
must never run in the UI's origin.

## ADR-8: Maven coordinates and Java packages

**Status:** Accepted
**Date:** 2026-10-24

Decision: groupId `de.vptr`; artifactIds `nucleus-parent`, `nucleus-core` and
`nucleus-app`; Java packages under `de.vptr.nucleus`.

Context and consequences: `de.vptr` is the maintainer's existing groupId, the
parent POM inherits devkit's `de.vptr.devkit` parent, and devkit's NullAway
default annotates the groupId's packages, so `de.vptr.nucleus` is covered
without further configuration. The project name `nucleus` is settled; see
[ADR-3](#adr-3-a-repository-of-its-own-published-under-carpenter-softworks) for
the name collisions.

`de.vptr` was chosen for consistency with the maintainer's other projects; no
alternative coordinate was weighed.

## ADR-9: Two modules, core without a framework

**Status:** Accepted
**Date:** 2026-10-24

Decision: `core` is plain Java with no Quarkus or Vert.x dependency; `app` is
the Quarkus application and depends on `core`.

Reason: protocol logic, parsing and verification are where the correctness
risk lies, and they benefit most from fast tests without a framework. A Maven
module cannot use what it does not depend on, so the module graph enforces the
boundary with no extra tool, whereas inside one module only a bytecode test
could police it. Mutation testing is planned to run on `core` without Quarkus
(#30).

Consequences: framework wiring, REST endpoints and database access live in
`app`; `core` exposes plain interfaces to them. The threading fence in
[ADR-10](#adr-10-the-threading-model-blocking-code-on-virtual-threads) is an
`app` test because that is where reactive types could arrive.

## ADR-10: The threading model, blocking code on virtual threads

**Status:** Accepted
**Date:** 2026-10-24 (more uses of `RoutingContext`: 2026-12-25, 2026-12-27;
fence widened beyond Mutiny: 2027-01-01)

Context: the core mechanism is one upstream download that fills the cache
while several clients read the growing file, each at its own pace, and the
download continues if the client that started it disconnects.

Decision: blocking code on `@RunOnVirtualThread`. No Mutiny and no reactive
types in the project's own code, except the Vert.x API named below; Quarkus
still runs on Vert.x underneath. The fence is `ThreadingModelTest`, ArchUnit
rules on bytecode, which catch the usual ways to break this, not every one. They
fail when project code depends on Mutiny, when a resource method does not run on
a virtual thread or returns a reactive type, when `@NonBlocking` or `@Blocking`
picks another thread, and when anything but `FillResponder` uses Netty, or
`FillResponder` uses more of it than `Unpooled` and `ByteBuf`, to send a buffer
without a copy. Each rule is proven by a fixture. The one for Mutiny reaches it
without an import (a fully qualified name and inferred types), which an import
ban would miss. Vert.x's core API is not banned: where Quarkus REST needs it, it
is called from a virtual thread and awaited, which no test checks. Of vertx-web,
code may take a `RoutingContext`, because only its `addEndHandler` tells beside
other users of the response that it is over, which is how a client that left is
noticed. A filter may also pass the request path it checked to the endpoint in
it, and the endpoint may read the client's address from it, and for the web UI's
listing the query parameter `after`. Code defines no routes, and
`RequestBoundaryTest` fails when it uses another class of vertx-web; no test
checks that a `RoutingContext` is used only for these.

Reason, from the measurements of
[the spike](https://github.com/Carpenter-Softworks/Nucleus/issues/1#issuecomment-6390447321)
(Quarkus 3.40.1, JDK 25, 24 cores shared with the load client, so the
server's ceilings were not reached):

- With 300 concurrent 1 GiB readers, virtual threads gave a time to first byte
  at p99 of 203 ms with 68 platform threads. On Quarkus worker threads the pool
  caps near 200, and the other 100 clients waited about 17 s.
- Virtual threads cost about 6% more CPU (118.0 against 111.8 CPU-seconds for
  200 readers). Neither a tuned worker pool nor a reactive variant was
  measured, so the comparison is against the default pool.
- `jdk.VirtualThreadPinned` at a 0 ms threshold had no events in 21 of 22
  steady-state windows (one JFR-internal event in the other); startup bursts of
  169 to 277 events come from class loading and first-use code. 25 carriers
  were in use under load.
- Hand-off from the event loop to the handler took 30 to 52 µs at p50 and 0.2
  to 0.7 ms at p99.
- Straight-line blocking code keeps the control flow that the project's
  static-analysis gates and branch coverage see. Retry, timeout and fallback
  inside reactive library operators are invisible to them. A blocking write
  waits for the socket, so TCP flow control gives backpressure without
  machinery.
- A mix of two models is where code blocks an event loop by mistake.

Rejected:

- **Mutiny and Vert.x for the data path.** It wins with tens of thousands of
  mostly idle connections, which is not this scale. Sharing one upstream
  stream between readers at different speeds would have to run at the slowest
  reader's pace or buffer, so the same disk-backed reader would be built anyway.
- **Mutiny where beneficial.** The boundary between two models is where
  mistakes happen.
- **Quarkus worker threads,** for the pool cap above.

Consequences: a test failing on `jdk.VirtualThreadPinned` after a warm-up
window is possible (#34), though it does not detect a virtual thread hogging a
carrier with CPU work. Reopen if the scale target becomes thousands of
concurrent connections, or if a needed Quarkus extension exists only in a
reactive form.

## ADR-11: The fill mechanism, hold-back and abort, with a length on every response

**Status:** Accepted
**Date:** 2026-10-24 (the Content-Length rule: 2026-10-25; closing the
connection and HTTP/2: 2026-12-23; responses without content: 2026-12-25)

Context: a client that reads a growing file receives bytes before the digest is
known, but no client may end up with a complete unverified file. Verifying
first gives the first client of a multi-GB layer nothing until the whole
download is done, and may trip client idle timeouts.
[The spike](https://github.com/Carpenter-Softworks/Nucleus/issues/1#issuecomment-6390447321)
measured the first byte of a 1 GiB fill at 6 to 68 ms with hold-back and 10.3 to
11.8 s verifying first.

Decision:

- A streaming fill holds back the final bytes (64 KiB in the spike) until the
  digest verifies. On a mismatch it aborts the connection, so nothing complete
  is delivered and nothing is published.
- **A response with content always carries `Content-Length`.** For an artifact
  it comes from the upstream's `Content-Length`; for rewritten metadata, from
  the project's own spooled copy. Hold-back with abort is used only on such
  responses.
- **An upstream response without a length is verified first:** downloaded
  completely, verified, then served with a length.

Reason, from the spike and [the issue #4
decision](https://github.com/Carpenter-Softworks/Nucleus/issues/4#issuecomment-6390488106):
with a length, the abort works for every client tried on HTTP/1.1. Maven 3.9.9
exits 1 and stores nothing (its checksum policy set to `ignore`, so the failure
comes from the abort), curl exits 18 on HTTP/1.1 and 92 on HTTP/2, the JDK
client throws, and the upstream sees no retry. Without a length (chunked), an
abort can silently become a success: Vert.x's `HttpServerResponse.close()` only
schedules the close and Quarkus REST then calls `end()`, which writes the
terminating chunk. 19 of 20 raw captures ended with it, and Maven reported BUILD
SUCCESS with a truncated jar in 3 of 3 runs. Quarkus REST's `StreamingOutput`
behaves the same way (10 of 20; Maven accepted a truncated jar in 1 of 3).

Rejected:

- **Verify first for everything.** First-byte latency of seconds to minutes on
  large artifacts.
- **Waiting on `ConnectionBase.closeFuture()`.** It makes chunked aborts work
  (0 of 20 ended cleanly; Maven failed 3 of 3), but through an internal Vert.x
  class that an upgrade could break without notice, and the failure would be a
  security one: truncated artifacts accepted.

Consequences: the code aborts through Vert.x's public `HttpConnection.close()`
and waits for it, which `HttpServerResponse.close()` does not allow. A
regression test pins that an aborted response never ends cleanly, with neither a
complete body nor a terminating chunk. On HTTP/2 the stream can still end
normally before the connection closes: curl reported an error in 18 of 20 later
runs, so there only the missing bytes tell the client. Every supported
client must be shown to treat a cut-off response as a failed download; a format
whose client does not falls back to verify-first. Also measured: 200
concurrent misses of one 1 GiB artifact caused one upstream GET with all 200
bodies matching; a disconnecting trigger client does not stop the fill; slow
readers do not slow the others; corrupt and truncated upstreams aborted every
connection, published nothing and left no temp files. Not covered by the
spike: Maven's resume with Range, crash safety, descriptor or thread leaks
after disconnect storms, and the verify-first path for an upstream without a
length (the spike answered 502 there).

## ADR-12: Serving cache hits, project Range code, no PathPart over HTTP/2, TLS at a reverse proxy

**Status:** Accepted
**Date:** 2026-10-24 (the listener reachability rule and the HTTP/2 pump left
open: 2026-11-26; HTTP/2 off and Quarkus's host validation: 2026-12-23; ranges
on a miss and responses without content: 2026-12-25)

Context: Quarkus REST's plain `Path` response handles a single range, but it
never returns 416 (an unsatisfiable range gets 200 with the full body), sends
no `Accept-Ranges`, and answers HEAD with 200 and no headers at all, not even
`Content-Length` ([issue #5
comment](https://github.com/Carpenter-Softworks/Nucleus/issues/5#issuecomment-6390488275)).
Throughput of a cached 1 GiB file on a single stream, from [the
spike](https://github.com/Carpenter-Softworks/Nucleus/issues/1#issuecomment-6390447321):

| Path | Throughput |
| --- | --- |
| Cleartext HTTP/1.1 (`sendfile`) | 9.9 GiB/s |
| TLS HTTP/1.1 | 1.2 GiB/s |
| TLS HTTP/2 via `PathPart` | 23 MiB/s (1.1 GiB/s with 8 streams) |
| TLS HTTP/2 via a plain read/write pump | 369 MiB/s |

Decision:

- Range, 416 and HEAD are project code. A `PathPart` entity with that code was
  correct in all 28 rows of the spike's matrix, on HTTP/1.1 and HTTP/2.
- `PathPart` is not used over HTTP/2: it is about 54 times slower than TLS on
  HTTP/1.1 on a single stream. A plain read/write pump, 369 MiB/s in the
  spike, is the measured alternative, not a decision.
- HTTP/2 is off (`quarkus.http.http2=false`). The proxy speaks HTTP/1.1, the
  check of `Host` against `publicUrl` does not see HTTP/2's `:authority`, and a
  refused response can end normally on HTTP/2
  ([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
- Zero-copy sending happens only on cleartext HTTP/1.1. The baseline deployment
  therefore terminates TLS at a reverse proxy in front of Nucleus, which talks
  cleartext HTTP/1.1 to it ([issue #22
  comment](https://github.com/Carpenter-Softworks/Nucleus/issues/22#issuecomment-6390488446)).
  That proxy is configured as trusted
  ([ADR-6](#adr-6-configuration-as-a-read-only-file-postgresql-for-the-cache-index)).

Rejected: relying on the plain `Path` entity, for the gaps above.

Consequences: the zero-copy finding was read from the Vert.x source, not
observed (strace was unavailable), so it is an inference. What a range gets on a
miss, and when a download is resumed, is in
[ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content).
The cleartext HTTP/1.1 listener of Nucleus must be reachable only from the TLS
proxy (bound to loopback or an internal network); trusting the proxy's forwarded
headers is not enough on its own. Bound to loopback, Quarkus would accept only
loopback names as `Host`, so that check is off in production. Nucleus's own
check, which sees REST requests only, takes its place. Every response with
content carries `Content-Length`
([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
Reusing one direct buffer per response cut server CPU by 21% against heap
buffers.

## ADR-13: 100% line and branch coverage, and what it measures

**Status:** Accepted
**Date:** 2026-10-24 (app's minimums and the coverage-data rule: 2026-11-28)

Context: with LLM-assisted development a test can reach every branch without
checking anything useful, and a coverage number can read as more assurance than
it gives.

Decision: JaCoCo minimums are 100% line and 100% branch, above devkit's
defaults of 90% and 80%, set in the root POM and restated in `app`'s.

What the number measures: that the project's own decision points, the bytecode
branches and lines of its own code, were executed by a test. It does not
measure:

- exception paths in general: the lines of a `catch` body must run, but which
  throw site reaches a handler is not measured, and neither are exceptions that
  propagate with no handler;
- behaviour inside libraries: a retry, timeout or fallback implemented by a
  library is invisible, and so is, for example, whether Vert.x closes a
  connection before or after it writes a terminating chunk;
- concurrency: interleavings are not branches.

devkit fails the build on a module with classes but no execution data
(`package-info` and `module-info` do not count), so each module with production
classes needs a unit test that runs under `make test`: integration tests alone
do not count.

Consequences: failure and concurrency behaviour needs behavioural tests that
assert outcomes, not coverage. At least:

- an aborted response never ends cleanly, with neither a complete body nor a
  terminating chunk
  ([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response));
- concurrent misses of one artifact cause one upstream fetch, and a
  disconnecting trigger client does not stop the fill;
- corrupt and truncated upstreams publish nothing and leave no temp files;
- crash recovery and descriptor or thread leaks after disconnect storms, which
  [the spike](https://github.com/Carpenter-Softworks/Nucleus/issues/1#issuecomment-6390447321)
  did not cover;
- the threading fence itself, proven by a deliberate violation
  ([ADR-10](#adr-10-the-threading-model-blocking-code-on-virtual-threads)).

Mutation testing (#30) checks that the tests assert something. PIT 1.30.1
worked on Java 25 in the spike, including with `@QuarkusTest`; its scores there
were `core` 77% mutations killed (85% test strength) and one `app` test class
39% (62%). The scores are not a gate yet.

## ADR-14: Dependency closure verified by checksum in CI and release builds

**Status:** Accepted
**Date:** 2026-11-26 (the Quarkus parent's artifacts: 2026-11-28; the whole
closure: 2026-12-29; the workflows' mirror: 2027-01-01)

Context: devkit's checksums cover the artifacts that devkit lists at its pinned
versions, not the rest of the project's dependency graph. In the build of the
application that left 221 of 1,687 files, among them 18 deployment modules of
Quarkus extensions, which run in Maven's JVM during the build, and 40 of the 140
jars that ship.

Decision: `.mvn/checksums.sha256` lists the SHA-256 of every artifact that the
build of the application resolves and devkit's list lacks, and those of the
plugin that makes the dependency graph. `make closure` builds the application,
makes that graph, and fails on an artifact that is in neither list or has
another hash than listed. First it proves that the check refuses something at
all. CI runs it for every pull request, and the dependency-graph workflow, which
holds a `contents: write` token, runs under the same two lists. A release may
publish only what `make closure` built.

In the workflows, Maven on the runner asks only Google's mirror of Maven
Central: Central answers some runs with 429, and the POMs of dependencies name
further repositories.

Rejected:

- **Verifying only releases and the dependency graph.** A stale list would show
  on the day of a release.
- **TLS to Maven Central alone,** as before the first release. It says nothing
  about bytes that change at the source or in a mirror.
- **Checksums in every local build.** devkit's wrapper lets an unlisted artifact
  pass, and the source it leaves to a project needs a file for each artifact.

Consequences: an artifact that a change of a dependency adds, a devkit bump
included, fails CI until `make closure-record` was run, and CI's later steps do
not run before that. The hashes are those that Maven Central served when they
were recorded: they show a later change, not an artifact that was malicious by
then. Maven's resolver skips snapshots, as it has to for the project's own
modules, so a dependency on a snapshot would pass. What only the gates and the
tests resolve, and local builds other than `make closure`, which
`docs/deployment.md` names for an installation, are covered by devkit's list
alone. For local builds that go through Nucleus (#36), what Nucleus fetches
takes the place of TLS to Central.

For Maven on the workflows' runners, what devkit's list lacks is taken on the
mirror's word, except in `make closure` and the dependency graph, and CI's cache
keeps it for later runs. A run that needs a file from the mirror fails while the
mirror is down or lacks the file.

## ADR-15: Future versions can be relicensed

**Status:** Accepted
**Date:** 2026-11-26

Context: [ADR-4](#adr-4-agpl-30-or-later)'s consequences rest on the copyright
holder being able to relicense future versions.

Decision: relicensing future versions stays possible. Past releases stay
AGPL-3.0-or-later.

Consequences: an outside contribution accepted without an inbound grant ends
this, because its author's copyright then covers part of every later version.

**Premise:** the copyright holder can relicense: every accepted outside
contribution came with an inbound grant permitting it (a CLA or equivalent).
**Guard:** watcher: re-check at the first outside contribution, before relying
on this entry or on ADR-4's relicensing consequence.

## ADR-16: A repository's upstreams are mirrors, tried in order on transient failure

**Status:** Accepted
**Date:** 2026-12-22 (a fallback's 404 and mixed registries: 2026-12-23)

Context: one upstream leaves an uncached artifact unavailable during an outage
or a rate limit. A second one helps, but what it is for decides how fetching,
trust on first use and serving stale behave.

Decision: `upstreams` is an ordered list of mirrors of the same content. The
next is asked only after a connection error, timeout, 5xx or 429. Any other
answer, a 404 included, ends the search.

Rejected:

- **One upstream.** Serving stale covers only what is already cached.
- **Falling through on 404.** That is a group repository: a name missing from
  the first upstream could be supplied by the second. It needs namespace routing
  ([ADR-5](#adr-5-pull-through-only)). A private and a public registry in one
  list carry the same danger, since a timeout is enough for the second to
  answer, so the example file warns against it.

Consequences: the recorded digest belongs to the repository and the immutable
coordinate, so different bytes from another mirror are a security event. Stale
content is served once every upstream asked has failed, and in the cases that
[ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)
adds. A fallback's 404 or 410 counts as such a failure, though it ends the
search: the client gets the stale copy if there is one, otherwise that answer,
which is not cached and is not an unpublish.

## ADR-17: Trust-on-first-use history, keyed without the upstream and claimed before the rename

**Status:** Accepted
**Date:** 2026-12-22 (the first upstream alone counts: 2026-12-25)

Context: an immutable coordinate must keep its bytes across eviction and
restarts. Cache mappings are keyed by repository and upstream identity (#13)
and stop applying when the routing or credentials of the first upstream change.
The others are mirrors of it and do not count
([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)).

Decision: the history is keyed by repository and path; the upstream is
recorded, not part of the key. It has no foreign key to the blob table. A fill
commits its claim after verification and before the file is renamed into place:
verify, claim, fsync the file, rename, fsync the directory, commit the entry.

Rejected:

- **The cache mapping's key.** Rotating a credential would erase the history,
  and the next fetch would be a new first use.
- **The claim in the entry's transaction.** A refused file would already be in
  the blob directory, and deleting it could remove a blob that another
  publication had just renamed and not yet committed.

Consequences: pointing a repository at an upstream with different bytes is
refused until the operator approves each path. So is the genuine file after a
bad first download that no digest vouched for: the history does not record how
far the first content was verified, and the operator settles it by the digest
the publisher names ([operations](operations.md)). The history only grows, and a
renamed repository starts a new one. A crash after the claim leaves a history
row without a cached file, which is correct.

## ADR-18: A minimum verification level per kind of content

**Status:** Accepted
**Date:** 2026-12-23 (set by the adapters, without a setting: 2026-12-31)

Context: upstreams advertise digests of different strength, several at once, or
none. Something has to decide which content may be stored.

Decision: the digests advertised put content on one of three levels: `VERIFIED`
with at least one of SHA-256 or stronger, `CORRUPTION_CHECKED` with only SHA-1
or MD5, `UNVERIFIED` with none of a known algorithm. Each format's adapter
states the lowest level it accepts for each kind of content, such as a release
file or a package's document. There is no setting. The cache index records the
level of each entry. A minimum that a new version of Nucleus raises applies to
stored content too: what is below it counts as missing.

Rejected:

- **A list of accepted algorithms per format.** It needs a second rule for a
  missing digest, which the lowest level covers.
- **A setting for each repository.** None has needed one, and it would gain
  little: the upstream that sends a file names its digest too, so one that lies
  passes at any level. On Maven Central, where only some artifacts have more
  than SHA-1 and MD5, demanding `VERIFIED` would refuse the others.
- **Serving stored content below a raised minimum.** Whether a client gets it
  would depend on when it was first requested.

Consequences: nothing can demand SHA-512, or tell SHA-1 from MD5. Content whose
digest covers another form, such as NVD's uncompressed JSON
([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)), is verified by
its adapter, and is `UNVERIFIED` here unless the adapter passes a digest of the
stored form. After a new version raised a minimum, content below it is
unavailable while the upstream is down, stale serving
([ADR-5](#adr-5-pull-through-only)) included, or for good if the upstream offers
no strong enough digest.

For some content the minimum is `UNVERIFIED`, which asks for nothing. The entry
of its format names it.

## ADR-19: Limits on fills, with a bounded wait and then a 503

**Status:** Accepted
**Date:** 2026-12-23

Context: a fill goes on when the client that started it leaves, so one client
could start many and walk away. Something has to bound them, and to decide what
a request gets when a bound is reached.

Decision: running fills are bounded in total, per upstream and per client. A
fill that finds no place waits for one up to a limit, and then everyone who
waits for it gets a 503 with `Retry-After`, or the stale copy where one can
stand in
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
It is given up earlier if nobody waits for it any more; one that is running goes
on, within a limit on its time and one on the bytes that nobody waited for. One
that only HEADs asked for can end sooner
([ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content)). Requests
that wait for their first byte and open readers are bounded in total, and one
too many gets the 503 at once. By default the total and an upstream's share
exceed a client's share. A client goes beyond its share only while few fills run
in all, by default fewer than 12. The four numbers of places for fills are keys
of the configuration file. "Client" means the token that a request was let in
with
([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)),
or without one the client's own network address. "Upstream" means the URL and
login of a repository's first mirror: repositories that share both share its
places, and a later mirror has no limit of its own.

Rejected:

- **Refusing a fill at once.** Package clients open many connections in a burst,
  which a short wait absorbs.
- **Waiting without a limit.** Clients time out before they learn anything, and
  the queue grows.
- **Waiting 13 seconds instead of ten.** pip gives up after 15, and in what is
  left the upstream has to answer, for a file of PyPI with the project's page
  first. Of two installs with uv that failed at ten seconds, one still did,
  tried against a stand-in for Nucleus.
- **Every free place of an upstream for one client.** A fill is not interrupted
  for another client, so the next client would find none until one ends.
- **Defaults that suit uv, such as 50 places for a client and 64 for an
  upstream.** uv 0.14 asks for up to 50 files at once, and with them it got no
  503. But the largest file depends on an upstream's share
  ([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)):
  it would shrink from a 17th of a quota to a 65th, and one client could hold
  most of an upstream's places. An operator can choose them.
- **Refusing numbers with which one client can take every place.** They do no
  harm where there is only one client, and a start would fail for an operator
  who only lowers the total to 12 or less. `docs/nucleus.example.yaml` says what
  to look at.

Consequences: with the defaults, a place beyond a client's share is taken only
if at most 12 fills run afterwards. Every client below its share has room at
that moment, so no client needs priority. But one that has 12 leaves the next
only four places of an upstream until its fills end, instead of eight.

uv gives up at its fourth 503, whatever `Retry-After` says, about 50 seconds
after it first asked. On 2026-12-29 it installed 20 files of 30 seconds each
through Nucleus with 12 places and failed with eight. 50 files of 12 seconds
passed too, but got their last place only as uv was about to give up. More files
or slower ones still fail, and where Nucleus's own connection is the limit, more
places help little. `docs/operations.md` says what to set.

Without a token, the share of a client is only worth something if Nucleus sees
the client's address. Behind the TLS proxy
([ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy))
every connection comes from the proxy, so without evaluated forwarding headers
such clients all share one client's places: eight by default, or up to 12 while
little else runs, and one more download gets a 503 if none of them ends within
ten seconds.
[ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)
settles how Nucleus gets the address. The baseline sets its proxy up for that
([ADR-27](#adr-27-the-single-node-baseline-behind-a-replaceable-tls-proxy-without-a-health-endpoint)),
and `docs/nucleus.example.yaml` asks it of any other proxy. Clients behind one
NAT or CI runner share an address and so a share, and all users of one token
share one wherever they are. A fill is charged to the client that started it, so
a client without a free place can get a resource refused for everyone who joins
its fill. That and what else one client can hold is
[#61](https://github.com/Carpenter-Softworks/Nucleus/issues/61). The numbers are
estimates.

## ADR-20: Ranges and conditions only for verified content

**Status:** Accepted
**Date:** 2026-12-25

Context: a response that begins before its content is verified is safe because
its last 64 KiB are held back
([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
A range that ends earlier would complete without that protection. A client can
send HEAD for many files that it never downloads.

Decision: content counts as verified if it is published when the response
begins, whatever its level
([ADR-18](#adr-18-a-minimum-verification-level-per-kind-of-content)): an npm
document is `UNVERIFIED` there and verified here. It gets its SHA-256 as a
strong `ETag`; one range gets a 206 or a 416, and a matching `If-None-Match` a
304. A range is ignored, which means a 200 with everything, if there are
several, if it is malformed or not understood, if the content is empty, for a
HEAD, and if `If-Range` is anything but that `ETag`.
Without a modification date to compare, `If-Modified-Since` and
`If-Unmodified-Since` are ignored. `If-Match` is ignored too, which RFC 9110
allows a cache.

Content still arriving is sent whole with a 200, whatever was asked. A GET of it
gets an `ETag` made up for that one response, which matches nothing later. pip,
which resumes by itself, sends it back in `If-Range` and so starts over instead
of continuing a download that was refused. A HEAD of it gets no `ETag`. Both get
`no-store`, since nothing would correct a cache that keeps them, and so does a
refusal.

HEAD of verified content gets the headers of GET. For missing content it starts
a fill, which ends once the upstream declares more than 64 KiB. Without a
declared length it downloads the content, but only for as long as a request
waits. A fill that only HEADs asked for is thus the one kind that can end sooner
([ADR-19](#adr-19-limits-on-fills-with-a-bounded-wait-and-then-a-503)). It goes
on if one of them found a stale copy
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason))
or if Nucleus has to read the content itself, as for a checksum file of Maven's
metadata
([ADR-29](#adr-29-maven-metadata-and-snapshots-with-checksums-made-from-the-stored-metadata)).
Of the upstream's headers only the content type is stored and sent, so its
`ETag` cannot end up on a rewritten body. Nothing verifies that type. Every body
goes through a buffer, a direct one above 64 KiB, from a file opened before the
head is sent. The zero-copy sending of
[ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy)
is not built yet
([#68](https://github.com/Carpenter-Softworks/Nucleus/issues/68)).

Rejected:

- **206 while the content arrives.** containerd, set to fetch in parallel, takes
  the first answer as valid for all ranges and misreads a later 200. A client
  could also continue a refused download from the next fill at once.
- **Waiting for verification before a 206.** Clients and proxies time out.
- **No `ETag` for arriving content.** pip then resumes without `If-Range`. After
  a refused download it got the end of a good copy, and finished successfully
  with a file whose beginning was wrong.
- **Ignoring a range that only says where to start.** That would also keep
  `curl -C -` from continuing a refused download, but no client without
  `If-Range` could resume any more, podman's reconnect included.
- **HEAD that always downloads.** Up to 1 GiB per file that nobody asked for.
- **HEAD passed upstream.** A second method in every adapter, and small content
  would be neither cached nor verified.
- **The upstream's `Last-Modified`.** Mirrors can disagree about equal bytes.

Consequences: ADR-11's promise holds for each response, not for what a client
puts together from several. `curl -C -` can keep the beginning of a refused
download, or of content that has changed since, and add the end of the current
one. wget does so even when it is sent everything. A 416 tells both that their
file is complete, whatever it holds. Only a digest check of the client's own
notices. Maven does not resume: after a download that was cut off, the next
build with 3.9.16, 3.10.3 and 4.0.0-rc-7 asked for the whole file, although it
was stored by then (tried once each on 2026-12-31, against a stand-in for
Nucleus). pip starts over even if only the network failed during the first
download. podman's reconnect and `curl -C -` fail while the content still
arrives. Each HEAD for large missing content asks the upstream anew, and so does
a GET after it. Without a declared length, a client that always gives up on its
HEAD early never gets an answer until a GET has fetched the content. A 304 and a
refused HEAD have no `Content-Length`.

## ADR-21: One client for upstream fetches, checking the address it connects to

**Status:** Accepted
**Date:** 2026-12-25 (the limit for a URL: 2027-01-02)

Context: an upstream, its DNS or a redirect can point Nucleus at an address
inside the operator's network. A check made before the HTTP client resolves the
name again can be bypassed, which a probe of the JDK's client showed.

Decision: every upstream has an `UpstreamClient` in `core`, and another for a
token service at another host. It is built on Apache HttpClient 5, and its
resolver hook returns only checked addresses. A name with any address outside
the public internet is refused, unless that upstream's `privateAddresses` permit
it. Only https and the hosts named for the upstream are fetched from, with
defaults for well-known registries; redirects are followed by hand, at most
five, with each hop checked. Credentials go to the origin of `url` and to
`tokenHost` only, and stay dropped once a redirect left it. A link that a
document names gets them only under the rules of
[ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version).
There is no global switch. Permitted addresses and CA certificates hold for all
hosts of their upstream, since a private registry can hand downloads to private
storage. `UpstreamFenceTest` fails when production code outside `core`'s
`upstream` package connects in one of the usual ways.

A URL above 8 KiB is refused, the first one and each redirect, with a message
that quotes nothing of it. A relative redirect is resolved against the URL that
answered. The time for that can grow with the square of the URL's length, and no
interrupt ends it: on 2027-01-02 a link of 500,000 characters, built for that,
took 1.6 seconds of a processor. A document of npm has room for one of 4 MiB,
which makes about two minutes (calculated). Read on the same day: of 184,186
links to the tarballs of 393 packages on registry.npmjs.org the longest had 166
characters, and of 357,524 links of the 400 most downloaded projects on pypi.org
265. No other registry was read.

For each request, everything up to the head of the final answer has to arrive
within a minute, and a body within the time a fill may take, or within a minute
if it may hold at most 1 MiB, as Maven's checksum files, signatures and metadata
do
([ADR-29](#adr-29-maven-metadata-and-snapshots-with-checksums-made-from-the-stored-metadata)).
A timer on a platform thread then cancels the request. A limit for each read
alone would never end a server that sends one byte at a time, or interim answers
without a pause.

For the order of mirrors
([ADR-16](#adr-16-a-repositorys-upstreams-are-mirrors-tried-in-order-on-transient-failure)),
a name with a refused address and a server without a valid certificate count as
connection errors, and the refusal is logged as a security event. So does a 200
with neither a length nor chunking, because nobody could tell whether it was cut
off. The search ends at a refused redirect, since there the upstream did answer,
and at a body that breaks off.

A token service is fetched like anything else, at one host: the upstream's
`tokenHost`. Credentials go to that host, never because a challenge names
another, and a token never leaves its mirror
([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)).

Rejected:

- **The JDK's HTTP client.** It gives no control over the address, and a stalled
  body has no timeout.
- **The JDK's `InetAddressResolver`.** It is one for the whole JVM, so it cannot
  tell which upstream a name is looked up for.
- **An own HTTP/1.1 client on sockets.** It needs no dependency, but about 250
  more lines of protocol code, and a handshake per request.
- **Vert.x's client.** It needs a bridge from a reactive body to a blocking one,
  the boundary ADR-10 avoids.
- **Wildcards for download hosts.** One on a storage provider admits anyone's
  bucket.
- **Ending the search at an invalid certificate or a refused address.** Whoever
  can cause one can also drop the connection or the DNS answer, which leads to
  the next mirror anyway.

Consequences: when a registry moves its downloads to another host, fetches fail
until the operator lists it, which the log names, or a release updates the
defaults. A list replaces the defaults, so an upstream that has one gets nothing
from such a release. `registry.k8s.io` has no defaults, because its project
declares its hosts unstable. Where IPv4 is reached through NAT64 under a prefix
that is not public, usually `64:ff9b::/96`, an IPv4-only registry needs that
range in `privateAddresses`, which also admits private IPv4 addresses behind the
translator. A translator with a prefix of the network's own inside `2000::/3` is
not recognised: its addresses count as public, private IPv4 addresses behind it
included. Such a range is neither needed nor accepted in `privateAddresses`, and
only a firewall keeps Nucleus from the private addresses behind it. Outbound
proxies are not supported yet (#67), and a JVM started with `-DsocksProxyHost`
sends every connection to that proxy. Of a name's addresses the first 16 are
tried, and the minute cannot end the library's way from one to the next: each
that accepts no connection takes its 10 seconds. An answer other than a 200
costs its connection if its body is longer than 8 KiB, and waits for a shorter
one that stalls. The limits of ADR-19 count by the name in the cache, so there
is none for a single mirror. After an `Error` in a fetch, such as memory running
out, the library closes all connections to that upstream: downloads that use
them break off, and the next request opens new ones. Three jars join the closure
of ADR-14.

**Premise:** HttpClient asks its resolver for every new connection, also for one
to an address in the URL, and connects to nothing but the addresses returned.
**Guard:** watcher: `UpstreamClientTest`, `refusesNameThatResolvesToLoopback`,
`refusesAddressInTheUrl` and `connectsOnlyToTheCheckedAddresses`.

## ADR-22: The store makes room for fills, with one lock against publications

**Status:** Accepted
**Date:** 2026-12-25

Context: a blob that was renamed into place and has no entry yet looks like
garbage, and content whose last entry is gone can be published again at that
moment. Quotas have to hold while files grow.

Decision: a publication holds a shared lock from before the rename until its
entry is committed and its size counted; removing index rows and their files
holds it exclusively, rows first. The overall quota is a required setting.

A fill is promised room before it writes, all of a declared length at once,
otherwise with each chunk, and the promises never exceed a quota. A promise
removes nothing. Room is made as the bytes arrive: if a quota has none, the
fill's own thread collects unreferenced content and then, if that is not enough,
evicts what was not used for longest, until the quota is at most 90% full, or
less if the fill needs it. Shared content counts in full in each repository and
once overall.

A fill gets the 503 of
[ADR-19](#adr-19-limits-on-fills-with-a-bounded-wait-and-then-a-503) if the
running downloads leave it no room, or if the disk would keep less than 1 GiB
free once they have taken what they are promised, as far as the quota lets the
files grow; content larger than a quota gets a 502, since waiting does not help.
Where a stale copy can stand in, clients get that instead of either
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
The refusal itself evicts nothing, and hits are served all the while. The disk
is checked again before each write, since it can fill up meanwhile: a running
download is cut off rather than take the last GiB. A request whose content was
evicted before it could be opened tries once more, and gets the same 503 if that
happens again. One that asks for stored content alone, as for a p2 artifact,
gets it the first time.

Leftovers of a crash are removed before the store opens. A start is refused, and
nothing in the store directory deleted or created but the lock file, in three
cases:

- The index lists content and none of it is intact on disk, as with a volume
  that is not mounted.
- There is content on disk and no store was ever opened with the database, which
  a row in it records at the end of the first opening. The first-use history is
  probably lost.
- Another process holds the lock on the file `lock` in the store directory, or
  Nucleus cannot open that file, as when the directory is missing. Nucleus never
  creates the directory.

Rejected:

- **Locks in the database** for publications. They would hold between processes,
  at the price of a transaction kept open across disk syncs.
- **A background collector with a grace period.** Quotas would be overrun
  between its runs, and content published again at the wrong moment could still
  be lost.
- **Making room for a declared length at once.** A download that is given up
  after its first bytes would have cost the content it never replaced.
- **Starting although nothing listed is intact.** It would fill the wrong disk
  under a volume that is not mounted.
- **Deleting the files when the database is new.** The operator has to know that
  the first-use history is lost before every artifact is trusted anew.
- **An empty index as the sign of a lost one.** A crash during the first
  download looks the same.
- **A default for the overall quota.** Nucleus cannot know what else needs the
  disk.
- **Choosing victims in SQL.** The list from the index is simpler and the rule
  stays in `core`, at the price of its size in memory.
- **Access times collected in memory.** A crash would lose them, for a write per
  entry and hour.

Consequences: a fill can wait for an eviction, a running one included. A start
reads the list of all stored content into memory. An eviction reads that of the
repository or of the whole store, whichever is short of room. With 100,000 files
an eviction took about half a second; a start and more files were not measured
([#72](https://github.com/Carpenter-Softworks/Nucleus/issues/72)). If the
database goes silent instead of failing, an eviction can hold up other downloads
for two minutes, and several waits can follow each other: 200 seconds were
measured, and there is no overall limit. Files already stored need no eviction,
but each lookup then fails only after 20 seconds. A declared length holds its
room until the download ends, at most two hours. Access times are recorded to
the hour, so order within an hour is approximate. Quotas count bytes, not
blocks. The disk is only seen as a whole: an evicted file that a client still
reads keeps its space, and content is not removed because the disk is short. A
file that cannot be deleted stops the making of room and a start until someone
sees to it. No eviction leaves an index entry whose file it removed; a commit
that PostgreSQL carries out after Nucleus gave up on it can, and such an entry
counts as a miss. A new database whose first start finds an empty directory,
because the volume was not mounted, counts as opened: the files on the volume
are then deleted at the next start.

**Premise:** one process uses a store directory and its database.
**Guard:** watcher: the lock file covers the directory only. Before a second
instance, or a rolling restart that overlaps, is supported, move the exclusion
into the database.

## ADR-23: A stored copy stands in when a refresh fails for a passing reason

**Status:** Accepted
**Date:** 2026-12-25

Context: indexes, tags and snapshots change upstream, so a stored copy has to be
fetched again at some point, and that can fail. The old copy keeps builds going,
but it can also hide a lost login, a removal, or someone who blocks updates.

Decision: an immutable resource is not fetched again while it is stored, and
neither are the checksum files and signatures of Maven's artifacts
([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror))
nor an NVD feed under its date
([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)). Any other is
current for its repository's `ttl` after its download was complete, by default
ten minutes. For `maxStale` after that, by default seven days, it may stand in
for a refresh that failed.

Requests for content that is not current share one fill. While a copy may stand
in, the fill holds all of the new content back until that is published, whatever
its size, so it can still end in the copy. It does so if the upstreams could not
be reached or answered 5xx or 429, if the body broke off, if a fallback mirror
answered 404 or 410
([ADR-16](#adr-16-a-repositorys-upstreams-are-mirrors-tried-in-order-on-transient-failure)),
if Nucleus has no place or no room for the fill, and if Nucleus refuses what an
upstream sent with a 200: a document that it does not serve, more bytes than
allowed, or content without a digest that fits. A refused certificate or address
counts as not reached
([ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to)).
Every other failure ends the fill as such: a 401 or 403, a refused redirect, new
content that a deny rule names, an unreadable index. For a token service see
[ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest).

Once a refresh has taken five seconds, requests get the stored copy, whatever
the refresh ends in. It goes on, unless it still waits for a place in Nucleus
and nobody waits for it, or until more than 1 GiB came that nobody waited for. A
HEAD does the same, and its refresh downloads the content.

If the first mirror answers 404 or 410 for a stored copy, `whenRemoved` decides.
`stop`, the default, deletes the index entry, so that a later outage cannot
bring the content back. `keep` serves the copy for as long as that is the
answer, whatever its age. Both are logged as security events. A 404 or 410 of
the first mirror is remembered in memory for a minute, for at most 4096 paths,
except that of an apt index
([ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass)).
Only time, a restart or 4096 newer paths end that.

After a refresh failed at all upstreams, with no answer, a 5xx or a 429, the
repository's stale copies are served without asking again for 30 seconds. Then
one refresh tries as soon as it has a place, and any answer to the repository
ends the pause. Until one has a place, each request for a stale copy waits its
five seconds. Content without a stale copy is asked for all the same, and its
failures start no pause: clients choose those paths, and one that always fails
would hold back every update.

After a refresh ended in refused content and the copy stood in, stale copies of
that path are served without asking again for a minute, for at most 4096 paths,
in memory. The repository's other paths are asked for as before.

This adds to ADR-16, which serves stale content once every upstream asked has
failed: a slow refresh, the pause, a lack of places or room, refused content and
`keep` lead to it too.

Rejected:

- **Each request falling back by itself.** A refresh that fails late has already
  given its clients new bytes.
- **Serving stale at once and refreshing behind it.** Clients of a healthy
  upstream would get old content, and nobody would see a 403 or 404.
- **A 502 for refused content, as at first.** Builds failed although the copy
  was stored.
- **The copy only for a wrong digest and what a parser refuses.** The web page
  that a mirror sends with a 200 would still be a 502 for PyPI and apt, and a
  document above its limit for most formats.
- **The copy after every failure but a few that are listed.** One that nobody
  thought of would hide behind an old copy. As it is, it is a 502, which shows.
- **No minute without asking after refused content.** A document that outgrew a
  limit stays refused until `maxStale` is over. Each request would download it
  again, wait for that up to five seconds and add a line to the log.
- **The repository's pause after refused content.** One such document would hold
  back the updates of all others.
- **Keeping the entry after a removal.** The next outage would serve it again.
- **Remembering missing paths in the database.** Clients choose the paths, and a
  minute is not worth a write.
- **Not asking a host at all for a while.** It would also help where the first
  mirror is dead and the content is not stored. But a client that finds a path
  on which an idle host stays silent could stop every new download from it.

Consequences: a slow upstream can lead to a stale answer although it works. A
failure that takes longer than five seconds, such as a 403 or a removal, is
logged but does not reach the client, and during the pause nobody finds out.
Clients learn nothing of refused content until `maxStale` is over, nor of a
login that expired, if the registry then sends a web page with a 200. A 401 or
403 ends in the copy too, and is not in the log, where Nucleus goes on without
the file: for the checksum files of Maven's metadata, and for a p2 JAR if the
plain XML in its place is then refused. New content above 64 KiB is not streamed
while an old copy can stand in. A dead first mirror delays each refresh and each
file that is not stored by its timeout. Stored content that never changes, such
as a release file or an image by digest, is not asked for again, so a takedown
does not reach it; stopping that takes a deny rule
([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)). A
stored NVD feed is not asked for again under its date either, and is served for
as long as its `.meta` is
([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)). Every refresh
downloads all of the content. Clients are not told that content is stale.

Who can block the upstream holds back updates until `maxStale` is over, and so
does a client that uses up the upstream's rate limit. So does who can make it
send what Nucleus refuses: the publisher of an npm package needs only one
version for that, since its document lists them all, and a later version that
repairs something does not arrive until the bad one is gone. If a later mirror
answers instead, what it has replaces the copy, even if it is older, for as long
as the first one is blocked. What the log says of that mirror is in
[ADR-29](#adr-29-maven-metadata-and-snapshots-with-checksums-made-from-the-stored-metadata).
A stale path on which the upstream keeps failing can win the one try after each
pause and start the next one, which keeps the others stale. A clock that is set
back makes copies seem younger, and those from after the new time count as
expired, the checksum files and signatures of Maven's artifacts and NVD's feeds
included.

A fill is charged to the client that started it
([ADR-19](#adr-19-limits-on-fills-with-a-bounded-wait-and-then-a-503)), so one
without a free place can leave everyone who joins its refresh with the stale
copy. A request for content that is not current needs a place among the pending
ones, so a client that takes all of them turns stored indexes into a 503. Both
are [#61](https://github.com/Carpenter-Softworks/Nucleus/issues/61).

Making room can evict a copy while its refresh runs; if that fails, its failure
is what clients get. An entry that is ignored, because its file is missing or
its level is below a raised minimum, is not deleted when the first mirror says
that the content is gone. The numbers are estimates.

## ADR-24: Deny rules are applied by the store and remove nothing

**Status:** Accepted
**Date:** 2026-12-25 (rules checked against their format: 2027-01-01)

Context: a compromised package has to stop being served. Deleting its file does
not do that, since the next request fetches it again. Hits, stale copies, new
fills and HEAD reach a client in different ways, and each format adds an
adapter.

Decision: the configuration names denied content by SHA-256, for all
repositories, and by path within one repository, which covers everything below
it. The store applies both, because all content passes through it. A denied path
is neither looked up nor fetched. Content with a denied digest is refused before
its download if the upstream announces that digest and no other SHA-256 as an
alternative, otherwise at its end, and never claims the first-use history
([ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename)).
If the upstream announces several and a rule names one of them, nobody gets any
of the content before its end was checked. A digest rule also covers content
that carries the named content inside itself for clients to use, such as an
image manifest that embeds its configuration
([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)).

A rule removes nothing, as a raised minimum does not
([ADR-18](#adr-18-a-minimum-verification-level-per-kind-of-content)), so what is
still stored when the rule is gone is served again. Stored content with a denied
digest is refused if the resource is immutable. For any other resource the
upstream is asked, since it may have replaced the content. If that fails for a
passing reason, in refused content, or for want of a place or room, the request
is refused, however old the denied copy is. Any other failure is answered as if
nothing were stored: a 502, or a 404 if the content is gone and not kept. The
store only marks such a copy as denied, and whoever looks it up must not serve
it.

New content that is denied is refused too, although an older copy may be stale;
requests get that one only once the refresh has taken five seconds
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
A refusal is a 403, and no other mirror is asked. The log names the rule, at
most once an hour for each repository and rule.

Rejected:

- **404.** Maven remembers it and does not ask again on the next build, even
  after the rule is gone.
- **502, as for other refused content.** npm and pip repeat the request.
- **Removing stored content at start.** A mistaken rule would destroy content
  that the upstream may no longer have.
- **Checks in the fills or the adapters.** Each new way to a client could forget
  them.
- **Package coordinates and wildcards.** Coordinates need a translation for each
  format, and a wrong pattern matches nothing without a sign. A mistyped path
  does too, so entries that cannot be a path stop the start.
- **Asking the formats' own path classes about a rule.** Their packages import
  the configuration's, so a call from there would make a cycle between packages,
  or need an interface and a class above all formats. So where a grammar
  decides, the patterns are copies of it, and a test has samples of each kind of
  path. For Maven, and mostly for p2 and apt, they describe likely mistakes,
  which no grammar knows.
- **SHA-1 and SHA-512 rules.** The index holds SHA-256 only, so such a rule
  would not reach stored content.
- **Holding back all content without an announced SHA-256 while a digest rule
  exists.** Large downloads from registries that announce none would wait until
  they are complete, and clients can time out.

Consequences: a rule needs a restart. A digest rule alone does not keep content
from clients if the upstream does not announce its SHA-256: each request
downloads it again and sends all but its last 64 KiB before it breaks off, and a
HEAD can get a 200. So a path rule is the normal way to block a package, and a
digest rule adds the same file under other paths. An immutable file that is
stored is safe from that until it is evicted. Denied content is evicted like any
other, and content under a denied path sooner, since nothing records its use.
Nothing remembers a denied digest either, so each request for a denied index or
tag asks the upstream and counts against its rate limit. Path rules are only as
good as the one canonical path an adapter gives each resource. A rule that names
another path for it covers nothing, so each is checked for common mistakes in
its format at the start
([#162](https://github.com/Carpenter-Softworks/Nucleus/issues/162)). One that is
known to match nothing, such as npm's `lib/1.4`, stops the start. So does one
that ends as the `.tgz`, `.jar` or `.deb` of an npm, p2 or apt package does in
its URL, such as `pool/main/f/foo/foo_1.2-1_amd64.deb`: only a package or a
directory that is named like a file could match it. One that a real directory or
image can match, such as Maven's `org.example/lib/1.4.2`, is kept with a WARN
line, since a right rule of that shape has no other spelling. Until someone
reads that line, Nucleus goes on serving what the rule was meant for. A mistyped
name is accepted without a line and covers nothing. So is `nginx`, meant for
Docker Hub's `library/nginx`: an organisation can have that name. A
configuration with a rule that is refused no longer starts after an upgrade from
a version that took it. One version on PyPI can take a rule for each of its
files. A denied tag leaves the image reachable by its digest and its other tags;
the digest of its manifest covers them all, since content of up to 64 KiB is
never sent before it is checked. Metadata can list a version that is then
refused. A rule does not reach a client that has another source, such as docker,
containerd and podman with Nucleus as a mirror, which go on to the registry
itself after a 403 ([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)).

## ADR-25: Maven releases, checked by the checksum files of their mirror

**Status:** Accepted
**Date:** 2026-12-25

Context: Maven Central has a SHA-1 and an MD5 file beside nearly every artifact,
and a stronger one beside some. This is also the first production endpoint, so
request paths, the client's address and content that a browser could run are
settled here too. npm asks for a scoped package with an encoded slash, which
[ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)
settles.

Decision:

- **Served** are release artifacts, checksum files and signatures, recognised by
  the Maven layout, and what
  [ADR-29](#adr-29-maven-metadata-and-snapshots-with-checksums-made-from-the-stored-metadata)
  adds. Everything else gets a 404 without asking the upstream.
- **An artifact** is checked against the strongest checksum files its mirror
  has: SHA-512 and SHA-256, asked for at once, otherwise SHA-1, otherwise MD5.
  Where both strong ones are there, both must match, and the SHA-256 lets a deny
  rule refuse the artifact before the download
  ([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)). It
  must reach `CORRUPTION_CHECKED`. A checksum file that cannot be fetched,
  unless a stronger one was read, fails the download as the artifact itself
  would: a 5xx, a 429 or a failed connection leads to the next mirror, anything
  else, such as a body that breaks off or is too long, to a 502. One that the
  mirror answers with another status, or that cannot be read, counts as not
  offered.
- **Checksum files and signatures** of artifacts are stored as they are,
  `UNVERIFIED`, after a check that they are what their name says. Their first
  use is not recorded
  ([ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename)):
  two honest mirrors can write the same checksum differently, and nobody
  publishes a digest that would settle it. Like artifacts, they are not asked
  for again while they are stored: the repository's `ttl`
  ([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason))
  is not for files of a release.
- **A request path** is decoded once and refused with a 400 if it then holds an
  empty or dot segment, a semicolon, a character that would need an escape or
  more than 1000 characters; an encoded slash is refused too, except the one
  after a scope
  ([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)).
  `PathFilter` does this before any resource is matched, and an adapter makes
  the key and the upstream path from the result.
- **All content** is sent with `nosniff`, a sandboxing Content-Security-Policy,
  as an attachment, and for no other site to load.
- **The largest file** is the smaller quota that applies, divided by one more
  than the downloads one upstream may run. So the downloads of one repository
  can never hold all the room, though those of two together can.
- **A client** without a token is its address, as a trusted proxy names it; an
  IPv6 client is one address, not its /64. Only loopback is trusted unless the
  operator names a proxy.
- **The upstream identity** names the first mirror and holds a slow hash over
  its URL, user name and password. It leaves out `allowedHosts`,
  `privateAddresses` and `caFile`, so that adding a download host or renewing a
  CA does not empty the cache.

Rejected:

- **Central's `X-Checksum-SHA1` header.** It comes with the body, so a wrong
  file sent with its own headers would pass.
- **Checksums computed from the stored file.** The index holds SHA-256 only, and
  an artifact can be too large to read for each request. Metadata is not
  (ADR-29).
- **Only the user name in the identity.** A new token with fewer rights would
  keep what the old one could see.
- **All mirrors in the identity.** A fallback added while the first mirror is
  down would hide the files already cached, just when they are needed.
- **A fixed largest size, checked at the start.** Small stores could not start.
- **Counting IPv6 clients by /64.** All machines of a LAN would be one client.

Consequences: the checksum finds damage on the way, not a mirror that lies and
has a matching checksum file beside its wrong one. An artifact whose published
checksum is wrong is refused, where Maven 3 only warns. A new artifact on
Central costs up to four upstream requests, a HEAD for a large one each time,
and a client that asks for its checksum file causes another; a missing one costs
one. Central takes about ten times as long to say that a checksum file does not
exist as to send one, so the first build through an empty Nucleus is several
times slower than from Central itself. Later ones are several times faster.

A new URL or login of the first mirror makes Nucleus fetch that repository
again. What another mirror sent stays cached when that mirror is removed or gets
a new URL or login, until it is evicted or the operator deletes it. If its files
were wrong, the genuine ones are then refused until the operator accepts each
([operations](operations.md)). Whoever reads the database can try out weak
passwords against the hash, slowly; the log leaves the hash out. The log and the
first-use record name the first mirror, also where another sent the file
([#77](https://github.com/Carpenter-Softworks/Nucleus/issues/77)). For most
content that can change, a line of its own names the host of a later mirror that
sent it, at most once an hour (ADR-29).

A proxy that appends to `X-Forwarded-For` instead of replacing it lets every
client choose its address, and a client with a whole /64 of IPv6 addresses can
take more than its share. With forwarding headers evaluated, Quarkus reduces a
repeated `Host` to its first value before Nucleus sees it, and lets a trusted
proxy's `X-Forwarded-Port`, `X-Forwarded-Proto` and `X-Forwarded-Ssl` change its
port, which can end in a 421, or in a client's choice among repositories that
differ by port only, if the proxy passes on a client's own. The headers on
content do not protect a UI on the same host, whose `style-src 'self'` would
admit a cached stylesheet: so the UI has a host that no `publicUrl` uses
([ADR-37](#adr-37-the-web-ui-behind-a-login-that-the-proxy-proves)).

## ADR-26: Access per repository, with tokens from the configuration file

**Status:** Accepted
**Date:** 2026-12-25 (`Bearer` as a second form: 2026-12-31)

Context: Nucleus fetches with the operator's logins, so whoever may read a
repository reads what those logins can. Its clients are build tools, which can
send a password but not follow a login page.

Decision: every repository states in `access` who may read it: `anonymous`, or
tokens by name. There is no default, and a repository whose upstream has a login
cannot be anonymous, unless `readsOnlyPublic` declares that the login reads only
public content ([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)).

A token is an entry in the configuration file: a name, the SHA-256 of the token
and the last day it works. Nucleus accepts only the form of the documented
command, 32 random bytes; a password of another form never works, even if its
hash is in the file. Clients send the token as the password of HTTP Basic; the
user name is ignored. The token alone as `Bearer` is to count as well, wherever
a Basic login does, which is not built yet
([#99](https://github.com/Carpenter-Softworks/Nucleus/issues/99)). The challenge
stays Basic. A missing, malformed, unknown or expired token gets a 401 with a
challenge, since Maven sends nothing without one, and a token that the
repository does not list a 403. Both come before the file is looked at. An
anonymous repository ignores credentials, which a proxy may have left in the
request.

The check gives a `Grant` for one repository. Only `AccessRules` creates one,
and `FillResponder` sends no content without it. So the check comes before every
hit, HEAD, range and download, before a stale copy
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason))
and before a deny rule
([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)). A
test fails for an endpoint class that never calls the check, and for cache
classes used outside the packages `fill` and `store` of both modules.

A token counts as one client for the limits of
[ADR-19](#adr-19-limits-on-fills-with-a-bounded-wait-and-then-a-503), from
whatever address it is used. Verified content of a repository that needs one is
sent with `Cache-Control: private`, whatever the adapter asks for, because not
every proxy's cache heeds `Authorization`.

People do not log in to Nucleus. The UI
([ADR-37](#adr-37-the-web-ui-behind-a-login-that-the-proxy-proves)) gets a host
name of its own and is off until one is configured. The TLS proxy asks for the
login there. A token never opens the UI, and a login there never opens a
repository.

Rejected:

- **A default for `access`.** A forgotten key would open the repository, or show
  only as 401s in builds.
- **A token for every client.** Public content needs none.
- **Tokens issued over HTTP.** That is state authored through the application,
  which
  [ADR-6](#adr-6-configuration-as-a-read-only-file-postgresql-for-the-cache-index)
  rules out, and it needs a login for people first.
- **Basic alone.** npm sends the `_authToken` that its own documentation shows
  as `Bearer`. It is the same random token, under the same checks.
- **A slow hash.** It protects passwords that people choose, and would cost time
  on every request of a build.
- **A 404 that hides the repository.** Maven would never send its token, and it
  remembers a 404 after the access was corrected.
- **Quarkus's security extensions.** Their hooks are reactive, which
  [ADR-10](#adr-10-the-threading-model-blocking-code-on-virtual-threads)
  excludes, and nothing here needs them.
- **A request filter.** It sees REST requests only, and an endpoint could still
  use the cache without it.
- **OIDC or local accounts.** They bring sessions and a write endpoint for a UI
  that only reads.

Consequences: a Docker Hub login that is only there for the rate limit makes
every client need a token, unless `readsOnlyPublic` declares it. Withdrawing a
token takes a restart. Refusals are logged without a limit on the rate
([#61](https://github.com/Carpenter-Softworks/Nucleus/issues/61)), and nothing
logs which token read a file. A restricted repository loses what its adapter
says about caching, a lifetime as well as a `no-store`. What a login fetched
stays cached after the login is gone, so a repository that becomes anonymous
opens that too, unless it is [deleted first](operations.md#tokens-for-clients).
`/v2/` names no repository, so it asks for a login if any OCI repository on the
host needs a token ([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)).
Nucleus cannot tell whether the proxy asked for a login: where a server block
without one takes requests for any host, a client can send the UI's `Host` and
any header through it. So the proxy proves it with a value that a client cannot
know ([ADR-37](#adr-37-the-web-ui-behind-a-login-that-the-proxy-proves)).

Nucleus refuses `anonymous` only beside `credentials` without `readsOnlyPublic`,
and takes the operator's word for that. An upstream with `privateAddresses` can
be a public one, and a secret in the path of a URL looks like any other path. So
the operator has to decide there whether everyone who reaches Nucleus may read
what it fetches.

**Premise:** every token is random, which the fast hash and the missing limit on
attempts rely on.
**Guard:** watcher: `AccessRulesTest`, `refusesAnUnknownPassword`: no other form
is accepted. The form alone does not make a token random; the documented command
does. Reopen this before Nucleus accepts a token that people choose.

## ADR-27: The single-node baseline, behind a replaceable TLS proxy, without a health endpoint

**Status:** Accepted
**Date:** 2026-12-25

Context: a homelab install needs Nucleus, PostgreSQL and a TLS proxy. Only the
proxy may reach Nucleus
([ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy)),
and Nucleus has to see each client's address
([ADR-19](#adr-19-limits-on-fills-with-a-bounded-wait-and-then-a-503)). It does
not notice when either is misconfigured.

Decision: Nucleus works behind any TLS proxy that alone reaches its port,
overwrites `X-Forwarded-For`, removes `X-Forwarded-Proto`, `-Ssl` and `-Port`,
passes `Host` and `Authorization` on, waits for an answer as long as Nucleus
takes, and neither caches, compresses nor cuts ranges. With one of those three
headers, Quarkus replaces the port in `Host`: a wrong port was accepted, and a
`publicUrl` with a port of its own refused. Those that Traefik sets do no harm,
since they name the port in `Host`. If any site of the proxy asks for a login,
no other site passes on a malformed `Host` such as `npm.example.org:443[`, which
Nucleus reads as that host. On the site of the web UI the proxy asks for a login
and removes `Authorization`
([ADR-37](#adr-37-the-web-ui-behind-a-login-that-the-proxy-proves)).

As a working example, `deploy/` holds a compose file, a Dockerfile for the jar
that `make` built, and a Caddyfile. Images are pinned by tag and digest. The
image of a release is built from the same Dockerfile
([ADR-39](#adr-39-releases-from-a-signed-tag-with-an-image-for-two-platforms)).

- Nucleus listens only on its address in an internal network that it shares with
  the proxy and in which the host has no address. PostgreSQL shares another one
  with Nucleus. Only the proxy publishes a port, on IPv4: Docker hands IPv6
  connections on from an address of its own, so those clients would all share
  one client's limit.
- The example's proxy is Caddy, since it needs neither a domain nor
  certificates. They come from its own CA or from files, never from a public CA.
  `docs/deployment.md` also shows how a Traefik that is already there takes its
  place.
- Nucleus and the proxy run on a read-only file system and without capabilities,
  the proxy as root. PostgreSQL keeps its image's defaults, and Nucleus is its
  superuser.
- The health check expects Nucleus's 421 for an unknown `Host`. The port opens
  only after the migration and the opening of the store. PostgreSQL has its own
  check.
- The database password is one environment variable, never part of the JDBC URL.
- The test of the packaged application runs in every `make test`.

Rejected:

- **No proxy in the compose file, only the requirements.** Nobody could then
  start Nucleus with TLS from one command.
- **nginx in the example.** Its defaults replace `Host`, pass forged forwarding
  headers and give up after 60 seconds; a lost override is not reported.
- **HAProxy in the example.** Sound, but every operator would have to make and
  renew certificates.
- **Traefik as the only example.** Sound, but it has no CA of its own, and
  without certificates it serves a self-signed one unasked.
- **`quarkus-smallrye-health`.** Five jars and a build extension for an answer
  that nothing in a compose file acts on: Docker does not restart an unhealthy
  container, and a restart would not bring a database back. By default its route
  is on the main port, past the checks of host and path. A check of the database
  in Docker's own health check would make things worse behind a Traefik that
  finds its containers through Docker: by default it drops the route of an
  unhealthy one and answers 404, which Maven remembers. Kubernetes or a monitor
  that needs readiness reopens this, then on Quarkus's management port.
- **The password in a file.** PostgreSQL and Quarkus need different formats, and
  Quarkus ignores a wrongly named file without a warning.
- **Another idle timeout than Quarkus's 30 minutes.** A longer one lets stalled
  clients keep their places longer
  ([#61](https://github.com/Carpenter-Softworks/Nucleus/issues/61)), a shorter
  one cuts off more content that has no declared length.

Consequences: whoever reaches the proxy can read every repository whose `access`
is `anonymous`
([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)),
so it does not belong on the internet, and certificates through a public port
443 are not offered. Docker shows Nucleus as healthy while the database is down.
Caddy's volume holds a CA key that can impersonate any host to clients that
trust it. Nucleus closes a connection on which nothing moved for 30 minutes,
also while it still works on the answer. The isolated networks need Docker
Engine 28. What the proxy does with content is checked with `deploy/checks/`, by
hand and before each release
([ADR-39](#adr-39-releases-from-a-signed-tag-with-an-image-for-two-platforms)).

**Premise:** only the proxy can reach Nucleus's port, and it overwrites
`X-Forwarded-For`.
**Guard:** watcher: the checks in `docs/deployment.md`, run after every change
in `deploy/` and after every devkit bump, which moves Quarkus.

## ADR-28: One place that reads XML, JSON and archives, with fixed limits

**Status:** Accepted
**Date:** 2026-12-25

Context: adapters have to read metadata from upstreams, to rewrite links and to
find digests. A small hostile document can take all memory or hold a thread, and
the JDK's XML reader opens the files and URLs that a document names. Its default
limits do not fit either: they refuse the metadata of every Eclipse release
measured, because they count each `&lt;` and `&amp;` and stop at 100,000.

Decision: only `core`'s `parse` package makes readers for XML, JSON, ZIP, GZIP
and XZ, and `ParserFenceTest` fails when other production code makes its own in
one of the usual ways. All of them count the bytes, for an archive, GZIP and XZ
both as they arrive and unpacked, over all entries. They read a stream, except
`GzipUnpacker`, which is handed the bytes
([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)). The other limits
are nesting, the length of names, numbers and strings, attributes per element,
different names per XML document, the size of a single XML item such as an
attribute or a comment, entries per archive, packages per index and the memory
for XZ. The values stand with the readers. Those for the size of a document are
about three times the largest one found on 2026-12-25 among 40 npm documents,
six of Maven and three Eclipse releases; the others leave more room.

XML is read with the JDK's StAX reader. A document with a DOCTYPE is refused,
even one that declares nothing. Two of the JDK's limits on the size of entities
are off, since without a DOCTYPE only the built-in ones such as `&lt;` are left.
Secure processing is not set, because this reader does not know the switch.

XML 1.1, which none of the documents found uses, is refused: for it the JDK
ignores the limit on depth and handles namespaces regardless.

`LimitedReader` adds what the JDK's reader lacks. That reader keeps every
different name in memory until the end, so 14 million of them in 120 MB took 1.5
GB of heap, and it lets one item be as long as the document. Namespaces are not
handled, because one tag would take as many declarations as fit into it before
anything could count them; declarations are attributes instead.

JSON is read with the streaming parser of `jackson-core`, which the application
already has through Vert.x, so no jar is added to what ADR-14 covers. Its cache
of names is off, since it kept over 100 MB of long names after a document. Input
that is not valid UTF-8 is refused.

An archive is never written to disk. It is refused if two entries have the same
name, if it has none, or if an entry starts like a ZIP.

The package also writes. `Parsers.jsonWriter` makes the writer for JSON, and
`HtmlWriter` writes HTML of at most 16 MiB
([ADR-34](#adr-34-pypi-indexes-asked-for-json-alone-with-pages-that-nucleus-writes)).
`RewrittenJson`
([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version))
and `RewrittenXml` are each a document with changes, and `PackedEntry` is an
archive with one entry. These three are streams that write while they are read.
`InspectedJson` ([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)) passes a
document on unchanged and shows it to its caller on the way. It holds a value or
a run of white space until the parser is past it, and the parser skips a string
of any length. So it refuses more than 16 MiB there, about three times the
largest JSON blob found in an image. `RewrittenXml` has fixed limits for the
document and for each item in it, so that this package can read again what was
stored. `PackedEntry`, `RewrittenJson` and, up to its 16 MiB, `HtmlWriter` take
the limit of their caller, which is the repository's largest file. The time of a
packed entry is fixed: otherwise each refresh would give the same content other
bytes and another `ETag`.

An exception of the stream that is read is passed on as it is, by readers and
writers alike, since its type decides whether a stale copy may stand in
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
The JDK does not do that by itself: its XML reader wraps the exception in one of
its own, and both this reader and the one for ZIP take an `EOFException` for the
end of their input in places.

Rejected:

- **Limits in the configuration file.** Nobody has needed one yet, and a key can
  still come later.
- **A limit that each caller passes to a reader.** An adapter could forget it or
  choose it too high.
- **Converting Jackson's exceptions in each caller.** An adapter could forget
  it.
- **Converting them in the fill.** What the `parse` package promises would
  depend on `fill`, and an adapter could not catch the refusal itself.
- **SAX or DOM.** SAX calls back instead of being read from, and DOM holds the
  whole document in memory.
- **Skipping a DOCTYPE** instead of refusing it. None of the documents found has
  one.
- **Jackson's databind.** It builds objects, and the metadata of one package can
  be 79 MB.
- **Jackson's check for duplicate names.** It keeps every name of an object: 1.3
  GB for 15 million of them.
- **The JDK's `XMLStreamWriter`.** It leaves tabs and line breaks in attribute
  values as they are, and the next parser reads them as spaces.

Consequences: a document that outgrows a limit cannot be served anew until a
release raises it. Where a stored copy may stand in, clients get that, for seven
days by default
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
A refusal can come after content was handed out, so an adapter uses nothing from
a document or an archive until its end was reached. Two equal names in a JSON
object are both passed on, and clients such as npm take the last one, so an
adapter has to do the same or refuse. An XML attribute looked up by its local
name can be one with a prefix.

What follows the entries of a ZIP, its directory included, is read to the end of
the stream but not looked at. An archive that is cut off or damaged there looks
complete, unless the stream itself fails, and entries that only the directory
names are not seen, while a client may find them. A digest from the same
upstream does not catch that, so an adapter that acts on an archive's content
must not pass the original on as checked. `UnpackedEntry` and `PackedEntry` are
for that: the adapter reads one entry and passes on an archive of its own.

A refusal of the package is a `RefusedDocumentException`, which the log marks as
a security event
([ADR-29](#adr-29-maven-metadata-and-snapshots-with-checksums-made-from-the-stored-metadata)).
Its text names the reason, a limit where one was passed, and never quotes the
document. More than the caller of `PackedEntry` or `RewrittenJson` allows, or
than `HtmlWriter` takes, is a `RefusedContentException` and no security event.
So is JSON that is not one object where one is asked for. For limits that the
JDK's XML reader checks, only the code in its message is read, since the text
around it quotes the document and is in the language of the machine. `FillLog`
still withholds the messages of the libraries, a `ZipException` of the JDK's ZIP
reader included. For bytes that are invalid in a document's encoding the JDK
also writes a line to stderr, which an `XMLReporter` does not stop; it names the
byte and quotes no text. An upstream can cause one with each
`maven-metadata.xml` and each document of a p2 repository that is fetched.

For JSON the parser that `Parsers.json` returns converts (`RefusingParser`): a
passed limit of Jackson's, JSON that is not well-formed and bytes that are not
valid UTF-8 leave it as a `RefusedDocumentException`, and every other
`IOException` leaves it as it is, an exception of the stream among them. A limit
that Nucleus sets is named, though a number that is longer than a string may be
can be refused as such a string. Only the name of Jackson's limit is read from
its message, at its own place, in whatever digits the machine's language writes
the counts before it. `getIntValue` and its siblings refuse a token of another
type, and a number too large for theirs, as JSON that is not well-formed,
although the document may be fine, so a caller looks at the token first.
Jackson's unchecked exceptions are not converted, and neither are those of a
method that a later `JsonParserDelegate` declares; the log still withholds their
messages, and a test that compares `RefusingParser` with `JsonParserDelegate`
fails for such a method.

XZ is read with `org.tukaani:xz`, since the JDK has no reader, and only for
apt's `Packages`
([ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass)).
It is not used for p2: of the seven repositories measured on 2026-12-27, each
one that offers XZ also offers the same document as a JAR. A p2 repository that
offers XZ alone cannot be served. `GzipUnpacker`, since
[ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta), takes a single
GZIP member without optional header fields. `PackagesReader` takes any, since
the indexes of public apt repositories have both. It also limits the total
length of the file names, which a request's path can make long, and all blocks
of an XZ share one dictionary: each would otherwise get up to 64 MiB of its own,
also an empty one, and 72 KB of those took four seconds. It refuses more than 64
empty GZIP members in a row: the JDK's reader calls itself for each, and some
thousands overflow the stack. The fence does not see every way around it:
`Properties.loadFromXML`, for example, passes.

## ADR-29: Maven metadata and snapshots, with checksums made from the stored metadata

**Status:** Accepted
**Date:** 2026-12-26 (Maven 4 measured: 2026-12-31)

Context: version ranges, plugins called by prefix and snapshots need
`maven-metadata.xml`, which changes. Maven asks for the document and then for
its `.sha1`. If the two do not fit, it asks for both once more. Then Maven 3
warns, or fails with `-C`, and Maven 4 fails. A web page or half a document sent
with a 200 replaces the copy that Maven 3 has, and it does not ask again until
its update interval is over. A 404 deletes that copy. A 502 does neither. Maven
4 kept its copy when it got a web page.

Decision:

- **Metadata** is served in every directory below the repository's root and kept
  for the repository's `ttl`. `maxStale` and `whenRemoved` apply as to any
  content that can change
  ([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
- **It is read to its end** before it is stored: it has to be one whole XML
  document whose root is `metadata`, of at most 1 MiB. A mirror gets a minute
  for that body
  ([ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to)),
  since the fill cannot give it up while the adapter reads it. Clients get its
  bytes unchanged, and none before it is verified.
- **It is checked** against the mirror's `.sha1`, or `.md5` if there is none,
  and must reach `CORRUPTION_CHECKED`. Without either, it is refused. No SHA-256
  of the mirror is passed on for it: nothing is sent before the store has
  computed the one that deny rules check. Metadata that `deniedDigests` names is
  thus downloaded before it is refused; a denied path is refused before any
  request.
- **Its checksum files** are not fetched for clients. Nucleus computes them from
  the metadata it has stored.
- **Timestamped snapshot files** are treated as release artifacts: checked the
  same way, never asked for again while stored, and with their first use
  recorded. Which build is the current one stands in the metadata.
- **A file named `-SNAPSHOT` itself** gets a 404 without asking the upstream. No
  setting turns snapshots on: the layout decides.
- **A path that becomes immutable later** does not exist here: whether content
  can change follows from its path alone. If a format ever has one, the store
  serves what it has under that path, whatever its age, and records the first
  use only at the next fetch. Such a format has to change that first.
- **A document that the `parse` package refuses** is logged as a security event
  that names the reason
  ([ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)).
  Another root, or more than 1 MiB, is an ordinary failure.
- **A later mirror** that sends content which can change is named in the log, at
  first and then at most once an hour for each repository and mirror host. Only
  npm's documents and NVD's `.meta` files lack that line so far
  ([#77](https://github.com/Carpenter-Softworks/Nucleus/issues/77)).

Rejected:

- **Caching the mirror's checksum files for the same `ttl`.** Metadata and
  checksum are then fetched at different times and can differ for a whole `ttl`,
  or for `maxStale` if only one refresh fails.
- **Checking metadata against `.sha512` and `.sha256`.** No client asks for
  them, so nobody notices a wrong one. On 2026-12-26 a public snapshot
  repository served such files that did not match its metadata, while `.sha1`
  and `.md5` did.
- **Metadata without a checksum file.** Nucleus would vouch for what it never
  checked.
- **Passing metadata on unread.** A web page sent with a 200 would be cached for
  a `ttl`, and clients keep it longer.
- **Snapshot files as content that can change.** Each would be downloaded again
  after every `ttl`.
- **Snapshot files without a first use.** After an eviction, other bytes would
  be accepted silently.
- **Serving files named `-SNAPSHOT`.** File and checksum could disagree, for
  files of any size, and the repositories measured answer 404 for them.
- **A look at the first-use history on every hit.** No format needs it yet.

Consequences: a new build is seen once the `ttl` is over, also with `mvn -U`. A
snapshot deployed again under the same name is refused until the operator
accepts it. The first-use history grows with every snapshot file fetched. While
an upstream replaces metadata and checksum one after the other, a refresh can
fail: clients get the stored copy for another minute, or a 502 if none may stand
in; Maven 3.10.2 and later then try again for 30 seconds. A document that is
whole but old or wrong is not noticed. Metadata above 1 MiB is not served until
a release raises the limit, and neither is metadata with a DOCTYPE or an entity
that XML does not define. Repositories that keep only `-SNAPSHOT` names are not
supported ([#86](https://github.com/Carpenter-Softworks/Nucleus/issues/86)). A
deny rule that names only a checksum file of metadata has no effect: the rule
for the metadata covers both. Of Maven 4, only 4.0.0-rc-7 was measured. Gradle
was not measured.

If the copy is replaced after a client got the document and before it gets the
checksum, the two do not fit, and Maven asks for both once more. Metadata that
is damaged on disk at the same size gets checksums that fit the damaged bytes,
so the client's own check does not notice it either. Every request for a
checksum file reads the stored metadata whole, a HEAD too, and a fill that such
a HEAD started goes on after the client has left. Metadata is the first content
of an adapter that can be stale, so what
[ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)
names for [#61](https://github.com/Carpenter-Softworks/Nucleus/issues/61) can
happen now: a client without a free place that starts a refresh leaves everyone
who joins it with the old copy, and one that takes all the pending places turns
metadata that is due into a 503.

A later mirror's metadata is taken as it comes, because `upstreams` lists
mirrors of the same content
([ADR-16](#adr-16-a-repositorys-upstreams-are-mirrors-tried-in-order-on-transient-failure)):
while the first one cannot be reached or answers 5xx or 429, a mirror that lags
sends builds back to older versions, and a hostile one can list versions that
were never published. The checksum comes from the same mirror and does not help.
This is accepted, and the log names the host. Keeping the stored copy instead
would hold new versions back although a mirror answers, and comparing dates
would mean acting on what the document says.

## ADR-30: npm packages, with rewritten metadata and tarballs keyed by version

**Status:** Accepted
**Date:** 2026-12-26 (npm 11 measured: 2026-12-31)

Context: the npm registry describes a package in one JSON document, which
`Accept` selects in a full or an abbreviated form and which links each version's
tarball on the registry's own host. Measured on 2026-12-26 with npm 10.9.9 and
pnpm 12.30.1: `npm install` and `npm view` ask for the full document, pnpm and
`npm outdated` for the abbreviated one, and `npm ci` for none where its lockfile
holds links, only for the tarballs under the file names there. Both write a
scoped package with an encoded slash (`@scope%2fname`). All 4,325 versions of 17
packages had a SHA-512 `integrity` and a `shasum`. This is the first adapter
with two representations of one resource
([#11](https://github.com/Carpenter-Softworks/Nucleus/issues/11)), and the first
that rewrites a document.

Decision:

- **Served** are package documents and tarballs:

  ```text
  document = name
  tarball  = name "/-/" unscoped "-" version ".tgz"
  name     = part | "@" part "/" part
  part     = [A-Za-z0-9-][A-Za-z0-9._-]*
  version  = digits "." digits "." digits [ "-" ids ] [ "+" ids ]
  ids      = [0-9A-Za-z.-]+
  ```

  `unscoped` is the last part of the name. Everything else gets a 404 without
  asking the upstream.
- **A representation is the end of the path.** A document is cached under
  `<name>/-/full` or `<name>/-/abbreviated`, each with its own entry, so one
  deny rule for the name covers both and the tarballs. A request is for the
  abbreviated one if its `Accept` names `application/vnd.npm.install-v1+json`,
  whatever else it holds, as the registry decides it. Nucleus sends an `Accept`
  of its own upstream, never the client's, and answers with `Vary: Accept`.
  Another format with representations does the same.
- **A document is rewritten while the fill reads it.** Only the links of the
  tarballs change: every `versions.<version>.dist.tarball`, by its place in the
  document and at every occurrence, becomes
  `<publicUrl><name>/-/<unscoped>-<version>.tgz`, made from the requested name
  and the version's key. The upstream's link is not read. The rewritten bytes
  are stored without a digest, `UNVERIFIED`, and nobody gets one before the
  document's end was reached, so each response has a length and a strong `ETag`
  ([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
  It follows the repository's `ttl` and `maxStale`. A document that is no single
  JSON object, or links a tarball for a version outside the grammar, is refused.
  So is one whose rewritten form is larger than the largest file of the
  repository, since a link can be far longer than the one it replaces.
- **A tarball** is cached under `<name>/<version>`, which the file name gives.
  It is immutable and its first use is recorded. A fill asks the mirror for the
  document of that one version, and for the abbreviated package document where
  that answer is no 200, is compressed, names another version or has no `dist`.
  A 200 that is no JSON object fails the fill. A mirror that is unavailable is
  asked nothing more, as with every request: the next one is. From the document
  it takes the strongest algorithm of `integrity`, or `shasum` if `integrity`
  has none it knows, and the link, which it fetches from the same mirror under
  the rules of
  [ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to).
  The upstream's login goes with that request only if the mirror's own host sent
  the document, without a request elsewhere on the way, and the link's path
  begins, as written, with the path of the mirror's URL or with one that the
  upstream's `credentialPaths` lists. Decoded once, the path must also be
  printable ASCII without a space, `%`, `?`, `#`, a backslash or a dot segment,
  where a `;` ends a segment too. Any other link that the client's rules allow
  is fetched without the login. A digest that cannot be read refuses the tarball
  before the download, also beside one that can. The tarball must reach
  `CORRUPTION_CHECKED`.
- **A version with neither digest is not served:** the store refuses its
  tarball, with a 502 and a security event.
- **The encoded slash** directly after a path segment that starts with `@`
  counts as a slash, in every repository. Every other one stays refused
  ([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)),
  also the one after a scope that holds another escape than that of its `@`.
- **`npm audit` is not supported.** Its POST gets a 405
  ([ADR-5](#adr-5-pull-through-only)).

Rejected:

- **The representation as a fourth part of the key.** A column in the primary
  key needs a migration that can run twice and touches five statements, for
  nothing that a path segment does not give.
- **`publicUrl` in the key of a document,** so that a change of it leaves no old
  link. It puts an opaque part into every path in the log and in SQL.
- **Rewriting each response.** A response would have no length before it ends
  (ADR-11), and each would be parsed again.
- **The digest from the stored document.** A fill must not read the cache, and
  `npm ci` asks for no document.
- **The abbreviated document alone as the source of the digest.** It was up to
  2.5 MB, for every new tarball.
- **The tarball under the registry's usual path instead of the link.** It fails
  for a registry with another layout, and for 28 old prereleases of express
  among the versions measured, whose file names lack a hyphen.
- **A rule that maps such a file name to its version.** Links from Nucleus use
  the version, so only a lockfile made elsewhere names such a file.
- **The encoded slash for npm repositories only.** The path is checked before a
  repository is known, so the repository would be matched twice.
- **Passing `npm audit` through.** It sends what is installed to the upstream,
  with the operator's login, and needs a client for POST.
- **Answering `npm audit` with no findings.** It would call a compromised
  package clean.
- **The login for every link at the upstream's host.** A document could then
  name a file of another repository on that host, and Nucleus would fetch it
  with the login.

Consequences: a mirror that lies supplies the digest and the tarball together,
as with Maven. npm names no SHA-256, so an entry in `deniedDigests` stops a
tarball only at its end
([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)): pnpm
then failed after three tries and kept nothing, and npm failed but left some
files of the package in `node_modules`. A new tarball costs two upstream
requests, or three where the mirror has no document for a single version.
Nothing checks the fill's time limit while those documents are read, each within
the limit of one body, so a mirror that sends them slowly holds one of the
upstream's places for that long
([#101](https://github.com/Carpenter-Softworks/Nucleus/issues/101)). A mirror
that answers the request for a single version with a 200 that is no JSON object
serves no tarball. A document is fetched whole again after each `ttl`
([#79](https://github.com/Carpenter-Softworks/Nucleus/issues/79)); the full one
of `npm` had 26 MB, and the largest found had 79 MB, which needs a quota of
2 GiB.

After a change of `publicUrl`, stored documents keep the old links until their
`ttl` is over, and for `maxStale` after that while the upstream is down;
[operations](operations.md) says how to drop them. When a package is removed
upstream, only the representation that was asked for is forgotten; the other
follows with its next request, and tarballs stay as release files do. A lockfile
from elsewhere that names a file without its version gets a 404. npm writes the
links of a document into its lockfile, so `npm ci` with it failed where Nucleus
could not be reached, also with the public registry configured; with
`omit-lockfile-registry-resolved` npm wrote no links and the lockfile worked
with either, at the price that `npm ci` then asked for each package's document
too. With the upstream cut off, that `npm ci` failed with a 502 once the
documents were older than `ttl` and `maxStale` together, where the lockfile with
links still installed from the stored tarballs. pnpm's lockfile held no links.
`npm install` skips its audit without a message, `npm audit` and `pnpm audit`
fail, and the registry's signing keys are not served
([#100](https://github.com/Carpenter-Softworks/Nucleus/issues/100)), nor are its
search and its dist-tags. Nor is the document of a single version
([#98](https://github.com/Carpenter-Softworks/Nucleus/issues/98)): with
`minimumReleaseAge` at 0, `pnpm add` of a package without a version asks for
`<name>/latest` and fails. With a version, a range or a tag, and with its
default setting, it does not ask.

The document of a package that links one version outside the grammar is refused,
so nothing new can be installed of it; the tarballs of its other versions are
still served
([#158](https://github.com/Carpenter-Softworks/Nucleus/issues/158)). None of
34,895 versions in 66 documents was outside it, and none of the 472 packages
whose documents the run by hand fetched was refused. A name in a document that
holds half of a surrogate pair fails the document too, since the JSON library
refuses it (jackson-core 2.21.10). A document that the `parse` package refuses
is logged as a security event that names the reason
([ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)).
Ordinary failures are, among others, an answer that is empty, starts with
another JSON value than an object or has a second value after it, a link to a
version outside the grammar, and a document that is larger than allowed, as it
comes or rewritten.

The rewrite keeps a client at Nucleus only while the upstream means well. A
package can name a dependency by a URL or a git repository, which a client
fetches by itself: npm 10.9.9 installed one, and pnpm 12.30.1 asked the foreign
host for it once and then refused to install it. Run against documents made for
it, npm also downloaded from a foreign link in a `versions` that is an array, in
the `_resolved` of a version without `dist`, and in `policyRestrictions`, none
of which is rewritten. pnpm, tried with `pnpm add` of the name alone, asked the
foreign host for none of the three: it ended with an error for two and did not
finish with the array within 60 s. They stay open, since closing them would
leave what a dependency by URL gives: only a network that leaves the clients no
other way out prevents such a download.

Whoever can make the upstream's document name a link, and may read the
repository, gets what the login may read below the mirror's URL and the paths in
`credentialPaths`; of a file whose digest they do not know, at most all but the
last 64 KiB, as of all content that is not verified yet
([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
Whether a publisher can choose the link depends on the registry's software.
GitLab's source builds it from the project's number and the package's name and
version, and takes nothing from the link in an uploaded manifest, which was read
on 2026-12-26, not tried; no other registry was checked for this. A redirect
with which the host answers such a link keeps the login within the origin
([ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to)),
so the limit is as good as that host's redirects. A link outside those paths is
still fetched, without the login, and so gives what the host shows Nucleus
without one. The price is a registry that links its tarballs outside its own
path: it serves no private one until the operator lists the path. One that
writes a character of its own path as an escape needs a listed path that ends
before it. On 2026-12-26 the registries of gitlab.com for a group and for the
instance linked the tarballs of one public package each below
`/api/v4/projects/`, and its registry for a project below its own path. No
private package was fetched from GitLab: its source takes a deploy token as the
password of a Basic login on these routes, and nothing in the routes read takes
a personal access token that way, which was read, not tried. Gitea's source
builds the link from the registry's URL and can escape a scoped name as
`%40scope%2Fname`, which is why the path is decoded once before its characters
are checked. Its start is compared as written, since a server can read `%2F` as
part of a name, as GitLab does in the place of a project. `credentialPaths` is
no part of the upstream's identity
([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)),
so listing a path does not empty the cache. A registry that redirects its
documents to another host and wants the login for the tarballs at its own gets
none there.

A repository that needs a token takes it as the password of a Basic login
([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)),
which both clients send for `_auth`, or for `username` with `_password`. The
`_authToken` of npm's own documentation is sent as `Bearer` and gets a 401 until
that form is built too
([#99](https://github.com/Carpenter-Softworks/Nucleus/issues/99)).

npm 11.21.3 was run by hand on 2026-12-31, as the guard asks: it asked for the
same documents as npm 10.9.9, and the installs without a lockfile and from all
three kinds of lockfile, the audits and both forms of the token ended as
described here. What npm does with foreign links was not run again.

**Premise:** npm and pnpm ask for a tarball under the link in the document, or
under `<name>/-/<unscoped>-<version>.tgz` on the configured registry, and fail
on a response that is cut off.
**Guard:** watcher: `NpmIT` for an install without a lockfile and for a response
that is cut off, with one version of each client
([ADR-32](#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)).
Before a new major version of a client is supported, run it with that version,
and by hand an install from a lockfile: with both clients from one that they
wrote through Nucleus, and with npm also from one whose links name another
registry and from one without links.

## ADR-31: NVD feeds, cached by the date in their `.meta`

**Status:** Accepted
**Date:** 2026-12-26 (dependency-check measured: 2026-12-31)

Context: NVD publishes each feed as a `.json.gz` beside a small `.meta`, which
gives the feed's date, its packed size and the SHA-256 of the unpacked JSON.
dependency-check compares that date with the one it imported last. Given a new
date and the old feed, version 13.1.0 imported the old content and reported
success, and it did not ask again once the right feed was there under that date.
That was measured on 2026-12-31 with generated feeds, and it is what the design
guards against.

Decision:

- **Served** are the yearly feeds, the modified feed and their `.meta` files,
  under NVD's names. Everything else gets a 404 without asking the upstream.
  dependency-check 13.1.0, given the pattern of the names and not the
  directory, asked for exactly these and, before them, for `cache.properties`,
  whose 404 it accepted.
- **A `.meta`** is content that can change, with the repository's `ttl`,
  `maxStale` and `whenRemoved`
  ([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
- **A feed** is cached under its name and the date in the stored `.meta`, and is
  not asked for again under that date. So it is downloaded when it is first
  asked for under a date, not when it ages. What is stored is of that date or
  newer, never older.
- **The check** is against the `.meta` of the mirror that sends the feed, asked
  for just before it. A mirror whose `.meta` is older than the stored one is
  refused, and so, as a security event, is one whose `.meta` has the stored date
  and names another hash. If the feed declares another length than its `.meta`
  names, both are asked for once more, and then the download fails. A feed that
  declares none is refused once it is longer than that, or at its end. The
  unpacked bytes are hashed as the feed arrives. Damage, a wrong hash and a GZIP
  that `GzipUnpacker` refuses are security events.
- **A feed is passed on while it arrives**, held back and cut off as
  [ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)
  says: dependency-check 13.1.0, sent a feed that ended 64 KiB early, failed
  its update and imported nothing of that feed.
- **Both files** are `UNVERIFIED` in the index
  ([ADR-18](#adr-18-a-minimum-verification-level-per-kind-of-content)), and
  their first use is not recorded
  ([ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename)):
  a `.meta` changes, and the feed stored under a date can be a newer one, so
  that a first use on record would later refuse the genuine feed of that date.
- **GZIP** is unpacked by `GzipUnpacker` in the `parse` package
  ([ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)).
  It is handed the bytes, because the fill stores them packed. It takes one
  member without optional header fields and with nothing after it, and at most
  2 GiB, packed or unpacked: about three times the largest feed found on
  2026-12-26, which unpacks to 705 MB.

Rejected:

- **A feed that ages by itself.** Every `ttl` would download it again, and a
  refresh of more than five seconds would give clients the old feed after the
  new `.meta`.
- **An "unchanged" answer in the fills**, which
  [#79](https://github.com/Carpenter-Softworks/Nucleus/issues/79) holds for
  every format. It would spare the download and leave the same gap.
- **Refreshing on a schedule.** It fetches what nobody asked for
  ([ADR-5](#adr-5-pull-through-only)).
- **The older feed when the new one cannot be fetched.** A client that goes by
  the date would record it under the new one.
- **`GZIPInputStream`.** It pulls its input, so the packed bytes would have to
  be recorded beside it, without a bound of its own.
- **Reading optional header fields.** None of the 26 feeds has one: the first
  ten bytes of each were read on 2026-12-26. A header with one is refused as not
  read, not as damage.
- **An ordinary failure for a GZIP that is refused.**
  [ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)
  wants a refusal of the `parse` package logged as a security event.

Consequences: if a new `.meta` is stored and its feed cannot be fetched, clients
get a 502 although the previous feed is stored. The same happens while a mirror
is behind the stored `.meta`, and while an upstream has replaced only one of the
two files and no feed is stored under the date. A stored feed is served only
through a `.meta`: while none can be fetched and no stored copy may stand in,
the feed gets that refusal. Feeds of old dates stay until they are evicted.

The date alone names a feed. If the upstream moves on before a feed is stored,
the newer one is stored under the older date and downloaded once more later, so
a client can get a feed that is newer than the `.meta` it read. A later mirror
that lags can replace a `.meta` with an older one, and the feed of that older
date is served then. A feed that is stored is not compared with the hash in the
stored `.meta`: if a `.meta` of the same date and another hash replaces that
one, as a later mirror's can, the stored feed is served beside it. If an
upstream replaced a feed without a new date, that feed would get a 502 while it
is not stored, until its `.meta` is asked for again. The hash finds damage and a
mirror that differs at the stored date, not a mirror that lies, which can name a
newer date.

A feed that outgrows the limit, or whose GZIP header gains a field, needs a
release. A mirror that packs the feeds itself can cause a security event with
each download, since `gzip` writes into the header the name of the file it
packs. A request for a denied feed still reads its `.meta` first
([#88](https://github.com/Carpenter-Softworks/Nucleus/issues/88)): a rule on the
`.meta` refuses the feed too, and while the `.meta` cannot be had, the feed gets
that failure and not the 403. A stored feed that only its digest denies is
downloaded again for every request, like a stored index
([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)).
Unpacking and hashing are CPU work on a virtual thread: a file at the limit, 2
MB that unpack to 2 GiB, took 0.85 s of one core where it was measured.

dependency-check 13.1.0 does not compare a feed with the hash in its `.meta`, so
the check of Nucleus is the only one. By default, dependency-check looks at the
feeds again four hours after an update at the earliest, and then asks for every
`.meta`. In a run soon after the first import, it downloaded only the modified
feed, not that of a year whose date was new too.

Not measured: whether NVD replaces a feed and its `.meta` together. On
2026-12-31 both files had the same `Last-Modified` for each of three feeds.

## ADR-32: End-to-end tests with real clients, in a network without a way out

**Status:** Accepted
**Date:** 2026-12-26

Context: whether a client treats a cut-off response as a failed download
([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response))
was only ever checked by hand. A test that can reach the internet can pass
because a client went around Nucleus.
[#21](https://github.com/Carpenter-Softworks/Nucleus/issues/21) first asked for
real clients of every format. This entry settles the harness, Maven,
dependency-check, npm, pnpm, pip, uv, the p2 director, Tycho, the clients for
container images and apt.

Decision:

- The module `e2e` holds tests only and depends on neither `core` nor `app`. It
  runs the packaged application. The boundary of
  [ADR-9](#adr-9-two-modules-core-without-a-framework) stays as it is.
- `make e2e` builds the application and runs them, and so does CI on every pull
  request. `make test` compiles and checks them, and runs only `ImagesTest`.
- Nucleus, PostgreSQL, the upstream and the clients are containers in one
  internal network in which the host has no address. Testcontainers starts them.
  The tests reach them through Docker only.
- `e2e/compose.images.yaml` lists every image by digest, where `make lint`
  checks it, except those built here (below). `make e2e-images` pulls and builds
  them. The tests never pull.
- The upstream is one small server on the JDK. The first segment of a path says
  how it behaves: well, with a wrong byte in every file or in one of several,
  cut off, cut off once, with a redirect, with a 503 from the second request on,
  with a challenge for a token, or with the second half held back until the test
  releases it.
- The tests generate all content. Maven fetches it as a build extension, which
  needs no plugin, so for it nothing of Maven Central has to be stored.
- One version each of Maven 3.9, 3.10 and 4 is tested, the last a release
  candidate.
- dependency-check 13.1.0 updates its database from NVD feeds that the tests
  generate
  ([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)). What it
  imported is read from that database.
- npm 10.9.9 and pnpm 12.30.1 install packages that the tests generate
  ([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)).
  They follow the links that Nucleus builds from `publicUrl`, which is `https`,
  so a small TLS pipe on the JDK stands in front of Nucleus for them, and for
  the clients for images. It copies the bytes in both directions unread and ends
  both connections when one ends, so a response that Nucleus cuts off reaches
  the client cut off.
- pip 26.2.2 and uv 0.14.0 install wheels that the tests generate
  ([ADR-34](#adr-34-pypi-indexes-asked-for-json-alone-with-pages-that-nucleus-writes)),
  through the same pipe. Both come from one image, uv's with Python. The
  upstream gives a path that ends in a slash the type of a JSON page, since
  Nucleus takes a page only with it.
- No published image with the p2 director was found. `make e2e-images` builds
  one from the pinned JRE image and the Equinox starter kit of Eclipse 4.42,
  which is pinned by its SHA-256. Such an image has a tag below
  `localhost/nucleus-e2e` and no digest of its own; `ImagesTest` checks that it
  starts from an image of the list. The director lists and installs from p2
  repositories that the tests generate
  ([ADR-36](#adr-36-p2-repositories-with-documents-packed-anew-and-checksums-from-the-stored-one)),
  over the same TLS pipe, since p2 turns `http` into `https`.
- Tycho 5.0.4 builds a plugin that requires a generated bundle. Its image is
  built too, from the pinned image of Maven 3.9: a build of the smallest Tycho
  project stores Tycho and all its plugins in a local repository, 135 JARs from
  Maven Central. Each build starts with a copy of that repository. The plugins
  are pinned by version, and Maven checks each file against the checksum on
  Central. The project's own list
  ([ADR-14](#adr-14-dependency-closure-verified-by-checksum-in-ci-and-release-builds))
  does not hold them: nothing of this image ships.
- apt 3.0.4 of Debian 13 updates from suites that the tests generate and
  installs packages that they build with `dpkg-deb`
  ([ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass)).
  A key made for the run signs the suites, with the JDK's own cryptography, so
  no OpenPGP library is needed. apt itself checks the signature. The upstream
  also stands in for the archive in a list of mirrors that names it after
  Nucleus, under a host name of its own, so that a request past Nucleus is
  recorded.
- docker 29.10.2 with each of its two image stores, the containerd 2.4.3 in it,
  podman 6.2.1 and crane 0.22.1 pull images that the tests generate, with the
  media types of the OCI and with Docker's own
  ([ADR-35](#adr-35-oci-images-pulled-by-tag-and-digest)). The upstream also
  stands in for Docker Hub and for another registry, so that a request past
  Nucleus is recorded.
- **No client is privileged** or gets a capability, a device or a security
  option, and `OciIT` checks its own. docker may then not unpack a layer. Its
  pull counts as good if the refusal to unpack is its only error: it begins to
  unpack only after its own check of the layer's digest, as a test shows with a
  wrong layer that does not come through Nucleus. For the other clients the
  tests check the content themselves.
- **Concurrent misses** are tested with two image clients. The upstream holds
  the rest of a layer back until both have written a part of it to their disks,
  so the requests overlap for certain, and it has to be asked once.

Rejected:

- **Privileged containers for docker, containerd and podman.** Their pulls would
  end without an error, but where Docker runs as root, as it does by default,
  such a container is root on the machine of everyone who runs the tests. What
  it adds is the unpacking, which Nucleus has no part in. The capability to
  mount alone is hardly less.
- **skopeo beside podman.** It reads registries with the same library.
- **Tests in `app`, in every `make test`.** Each push would take longer and need
  the images of all clients.
- **A compose file instead of Testcontainers.** It needs no dependency, but a
  killed run leaves its containers behind, and each step is a command whose
  output has to be read.
- **A recorded part of Maven Central.** It would run real plugins, but its bytes
  have to be fetched, checked and renewed, and each CI run would depend on
  Central. Tycho cannot do without real plugins, so for it alone each CI run
  does; nothing of them is recorded.
- **A list of the SHA-256 of Tycho's plugins.** Every update of Tycho would need
  a new one.
- **An image with the director in a registry of our own.** It would have a
  digest, but someone has to publish it and keep it current.
- **The archive of the Eclipse platform for the director.** It is of the same
  release, but has 87 MB instead of 18, and each CI run downloads it.
- **nginx for the good files.** One more image, and nothing about it is tested.
- **The upstream in the test's own JVM.** The network would need a way to the
  host.
- **An internal network without the isolated mode.** Its containers reach what
  listens on the host.
- **Quarkus's own TLS listener.** It needs no code, but the tests would then run
  a listener that the baseline deployment does not use
  ([ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy)).
- **Caddy in front of Nucleus.** `deploy/checks/` checks the proxy, and each of
  these tests would also depend on what Caddy does with a response.
- **pypiserver as the upstream of pip and uv.** It sends HTML alone, which
  Nucleus does not read.

Consequences: every client tested here treats a response that Nucleus cut off as
a failed download, which ADR-11 demands of every client, and a test fails when
one of them stops. Besides Tycho's, no real Maven plugin is run. Nor are the TLS
proxy and `deploy/Dockerfile`: `deploy/checks/` checks these two, by hand
([ADR-27](#adr-27-the-single-node-baseline-behind-a-replaceable-tls-proxy-without-a-health-endpoint))
and in the release workflow
([ADR-39](#adr-39-releases-from-a-signed-tag-with-an-image-for-two-platforms)).
Concurrent misses are tested with images alone, since a Maven build cannot prove
that two requests overlapped. Clients that leave and eviction are tested below
the client only: no client triggers an eviction reliably, and one that is killed
is only a closed connection. Stale responses do not apply to releases
([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)).
dependency-check runs with `--updateonly`, and with its version check, hosted
suppressions, Known Exploited Vulnerabilities and RetireJS switched off: each of
these would go to the internet. No scan is run. It does not retry a download
that was cut off, and a later update fetches it again. A wrong byte already
damages the GZIP, so no end-to-end test reaches the check against the SHA-256 in
a `.meta`, which is tested below the client. Allowed one retry, pnpm asked again
for a tarball that was cut off, and npm did not: a second `npm install` fetched
it. Both only install without a lockfile, so neither `npm ci` nor a lockfile
from elsewhere is tested; with npm both were run by hand
([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)).
Allowed one retry, pip and uv both get a wheel that was cut off once within the
one install. pip asks for the rest of it, and Nucleus answers with the whole
file ([ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content)). For a
wheel that is cut off every time, uv asked four times. Both take JSON and
install wheels, so neither the HTML page nor a source distribution is tested,
nor is a stale page. docker unpacked and ran an image from Nucleus only by hand,
on 2026-12-28, with its new image store; with the older one that was not tried.
podman runs only with a variable of its own that is not documented and that a
later version can drop, and containerd is asked with `ctr`, not by Kubernetes.
Not run with a real client are a login at a real registry, and containerd or
podman with Nucleus in the registry's place where the repository needs a token
([#143](https://github.com/Carpenter-Softworks/Nucleus/issues/143)). The text of
docker's refusal can change with its image, and the tests of good pulls then
fail. apt asks Nucleus over plain HTTP and is tested with suites. Not tested
with it are flat repositories, a redirect to another host, a download that is
cut short every time, and a list that is past its `Valid-Until`. The push hook
does not run these tests, so only CI stops a regression that they alone find.
Renovate proposes newer clients (`renovate.json`), so the versions named here,
apt's aside, are those that were tested first, and `e2e/compose.images.yaml`
pins the current ones. The tests need Docker Engine 28. Each CI run builds the
images of the director and of Tycho anew, so it fails while
`archive.eclipse.org` or Maven Central is down. The director asks once for a
bundle that was cut off and does not try again. Its own checks would refuse the
bundle too, so that test switches them off, and a direct install of the same
wrong byte then succeeds. For each install the director also sends one `HEAD /`
to the host, outside the repository's path.

**Premise:** in an internal network in Docker's isolated mode, a container has
no route out and the host has no address.
**Guard:** watcher: `IsolationIT`, which also shows that its checks find both in
an ordinary network.

## ADR-33: A stop breaks off running downloads and frees the store last

**Status:** Accepted
**Date:** 2026-12-26 (a stop measured: 2026-12-31)

Context: a lock keeps a second Nucleus out of the store directory
([ADR-22](#adr-22-the-store-makes-room-for-fills-with-one-lock-against-publications)).
Nucleus freed it while downloads could still run. Another one that started at
that moment took their files for leftovers of a crash and deleted them.

Decision: a stop interrupts the running downloads and waits up to five seconds
for their threads. Clients see a connection that closes too early, as with
refused content
([ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)).
No stale copy stands in for a download that the interrupt ended. Fills run on
`StoreThreads`, and the lock is freed only if none of these threads is left.
Otherwise it goes with the process, and Nucleus keeps a reference to its file
until then, since a garbage collection frees a lock that nothing refers to. So
no order in which Quarkus ends things can free it too early.

Rejected:

- **Waiting for running downloads.** Only Quarkus can, with
  `quarkus.shutdown.timeout`, since it closes the connections before Nucleus
  hears of the stop. It serves new requests meanwhile, so a withdrawn token or a
  new deny rule would take effect late. Large downloads would break off anyway,
  and Docker's ten seconds would have to be raised too. It can still be added by
  configuration alone.
- **Leaving downloads to the end of the process.** They would fail as the
  database and the connections close under them, and the log would blame those.
  A restart within one JVM, as in tests, would find the store locked.
- **A lock that `BlobStore` frees with the last content being written.** It
  covers writers of every kind, but once the store is open there is only one.
- **An order among beans.** Quarkus promises none.
- **A setting for the five seconds.** Nothing is lost when they are over.

Consequences: a restart fails builds that are downloading, and what had arrived
is fetched again. A fill that the interrupt ended is logged with it, or with the
index as the reason if a statement was interrupted. Not every download that a
stop breaks off leaves a line: one from a stored file does not, or only
Quarkus's `Worker thread pool exhaustion` with a 503 that no client gets. The
connections are closed then; there is no shortage of threads. The interrupts go
out one after another, and one that meets an fsync returns only after it. A fill
that gets its interrupt late for that reason, or that does not notice it, such
as one waiting for DNS, delays the stop by up to five seconds. One whose
interrupt has not come by then goes on, and if a request of it fails as the
connections close, the log blames the upstream. A lock that was left to the
process fails a second start in the same JVM, which only dev mode and tests
make, and that failure frees it for other processes. An interrupted publication
can leave a file without an entry, which the next start deletes. PostgreSQL can
still carry out a statement that the interrupt ended for Nucleus, also after the
lock is free: an entry without its file counts as a miss
([ADR-22](#adr-22-the-store-makes-room-for-fills-with-one-lock-against-publications)).
A recorded first use stays. So do the checksums that apt's indexes name
([ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass)):
a request's own thread records them in the database, outside `StoreThreads`. The
lock need not cover that, since one statement adds all those of an index and
nothing removes them. Quarkus sets no limit on the stop as a whole; if it hangs,
Docker kills the process, which is safe like a crash.

Measured on 2026-12-31 with eight downloads running: Nucleus was gone 0.4 s
after the signal, and all eight clients saw a failed download. With
`quarkus.shutdown.timeout` at 20 seconds, all eight completed and Nucleus was
gone after 5.9 s. A request sent one second after the signal was still answered
then, and a second Nucleus that started meanwhile was refused.

**Premise:** once the store is open, only fills write into it or remove index
entries.
**Guard:** watcher: before anything else does, run it on `StoreThreads`, or move
the lock into `BlobStore`.

## ADR-34: PyPI indexes, asked for JSON alone, with pages that Nucleus writes

**Status:** Accepted
**Date:** 2026-12-27 (pages and clients checked again: 2026-12-31; pages kept in
memory, and uv's proxy index: 2027-01-01; the settings, and the cost of a page
with a long URL: 2027-01-02)

Context: a Python index describes a project on one page, which `Accept` selects
as JSON (PEP 691) or as HTML (PEP 503), and which links each file wherever the
index keeps it: pypi.org on another host, `files.pythonhosted.org`. Measured on
2026-12-27 on pypi.org: of 448,083 files in 1,999 projects, the 500 most
downloaded and others drawn at random, every one had a SHA-256 and every link
was absolute; in a first sample of 60,447 files no file had another digest, and
all 45,341 wheels named the SHA-256 of their metadata file. Of the 2,904 pages
that answered among the 3,000 most downloaded projects, the largest, of
`ddtrace`, had 31.3 MB as JSON, the next, of `pydantic-core`, 9.9 MB, and 150
had more than 1 MiB. pip 25.1.1 names JSON first in its `Accept` and takes HTML
too. Where a page names a metadata file it asks for that before the wheel, and
the install fails when the file is not served or does not match its digest. uv
0.14.0 does the same. PEP 833 froze the HTML page at version 1.4 on 2026-05-20.
devpi sends JSON with relative links; pypiserver and Gitea send HTML alone. This
is the second adapter with two representations of one resource
([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)),
and the first that writes one of them itself
([#15](https://github.com/Carpenter-Softworks/Nucleus/issues/15)).

Decision:

- **Served** are a project's page, its files and their metadata files:

  ```text
  page     = project [ "/" ]
  file     = project "/" filename | "-/files/" *( directory "/" ) filename
  metadata = file ".metadata"
  project  = alnum [ *( alnum | "." | "_" | "-" ) alnum ]
  filename = [A-Za-z0-9_][A-Za-z0-9._+!-]*
  ```

  A file name does not end in `.metadata`, and a directory is any segment that a
  request path can have. Every spelling of a project is answered, without a
  redirect, and cached under the name that PEP 503 makes of it: lower case, with
  one `-` for each run of `.`, `_` and `-`. Everything else gets a 404 without
  asking the upstream, the list of all projects included.
- **`publicUrl` is the index.** A page is at `<publicUrl><project>/` and a file
  at `<publicUrl><project>/<filename>`. The `url` of an upstream is its index
  too, what a user gives pip as `--index-url`.
- **A file is also answered at `-/files/<directories>/<filename>`,** with or
  without `.metadata`, which is what a proxy index of uv asks for
  ([#113](https://github.com/Carpenter-Softworks/Nucleus/issues/113)). The
  directories are ignored. The project is what precedes the first `-` in the
  name of a wheel or an egg, and else what precedes the last hyphen before a
  digit, or before `v` and a digit. The cached path is `<project>/<filename>`
  here too, so a deny rule and the first use cover both spellings, and link and
  digests come from the project's page. A file whose name gives another project
  is looked for in that one, which mostly ends in a 404, and a rule for its own
  project does not cover it there. A name that gives none gets a 404. Measured
  on 2027-01-01 on the pages of the 400 most downloaded projects of pypi.org and
  of 400 others drawn at random from a list of the most downloaded: right for
  all but 69 of 461,024 files, without 36 whose names are outside the grammar.
- **The JSON page links a file there only where `artifactBaseUrl` is set,** the
  upstream's link begins with it, and a request for the new link leads back to
  the same project and file name. What follows `artifactBaseUrl` is taken over
  as it is written, since uv puts it into `uv.lock`. Every other file is linked
  at `<publicUrl><project>/<filename>`, on which uv fails instead of writing a
  wrong `uv.lock`. The HTML page links every file so, since uv asks for JSON.
- **An upstream is asked for JSON alone.** Nucleus sends
  `Accept: application/vnd.pypi.simple.v1+json`, never the client's, and takes
  only a 200 of that type as a page. No HTML is read.
- **A page is cached once for each representation,** under `<project>/-/json`
  and `<project>/-/html`, `UNVERIFIED`, following the repository's `ttl` and
  `maxStale`, and answered with `Vary: Accept`. A request gets the JSON page if
  its `Accept` names the JSON type, whatever else it holds and whatever the
  weights, otherwise the HTML page.
- **A page also stays in memory for a minute after it was asked for,** as the
  bytes that the mirror sent, with the mirror, the URL that answered and whether
  the mirror's own host sent it. Files and metadata asked for in that time are
  looked up in it. Those that need the same page at once wait for one reading
  and share its failure. Link and digests still come from one page of one
  mirror. A fill of a page always asks the mirror. What it gets takes the place
  of the kept page, of whichever mirror, unless that one was asked for later. A
  repository keeps at most what `limits.pypiPages` says, 64 MiB by default, and
  no page above that or above 16 MiB. The one that was kept first goes first. A
  page that is too large is read anew for each file. The look-ups in memory
  share their places with those of
  [ADR-36](#adr-36-p2-repositories-with-documents-packed-anew-and-checksums-from-the-stored-one):
  with no download to wait for, one client could keep every processor busy with
  names that do not exist.
- **The JSON page is the upstream's, rewritten while the fill reads it.** In
  each entry of `files`, by its place in the document and at every occurrence,
  `url` becomes Nucleus's own link, and `core-metadata` the digests that Nucleus
  will check for the metadata file, or `false`. `dist-info-metadata` and
  `data-dist-info-metadata` are left out. Everything else passes as it is.
- **The HTML page is written by Nucleus** from the same JSON, in memory, at most
  16 MiB and 65,536 characters for one text of the index, always as version 1.4,
  with both `data-core-metadata` and `data-dist-info-metadata`.
- **A file that Nucleus cannot name is left out of both pages.** An entry whose
  `filename` is missing, is no string or is outside the grammar is not written,
  and no fill finds it; the rest of the page is served. The rewrite holds one
  entry at a time for this, at most 64 KiB, since the name is not the first
  member of its entry.
- **A file** is cached under `<project>/<filename>`. It is immutable and its
  first use is recorded. A fill asks the mirror for the project's JSON page,
  unless that is in memory, takes the entry with that file name, its digests and
  its link, which it resolves against the URL that answered the page, and
  fetches the link from the same mirror, with the upstream's login only under
  the rules of ADR-30. A link above 8 KiB counts as none: the time to resolve a
  relative one grows with the square of its length, and one of 2 MB took 25 to
  27 seconds. The file must reach `CORRUPTION_CHECKED`: with `md5` alone it is
  served, without a digest that Nucleus knows, or with a malformed one, it is
  refused before the download, with a 502 and a security event. The page still
  lists such a file.
- **A metadata file** is cached under `<project>/<filename>/metadata`, so that a
  deny rule for the file covers it, with its own first use and the digests that
  the page names for it in `core-metadata`, or in `dist-info-metadata` where the
  entry has no `core-metadata`. A page of Nucleus names one only with a digest
  that Nucleus knows; a request for another gets a 404.

Rejected:

- **Rewriting the upstream's HTML with a reader of our own.** A reader of HTML
  over hostile input needs tags, quoting, character references, comments and
  `<base>`, and every difference from a client's parser lets a link through
  unrewritten.
- **An HTML library.** A new dependency for the same job.
- **A model of the page, written out as both representations.** It drops the
  keys it does not know, which a later version of the API adds.
- **Fixed `simple/` and `files/` below `publicUrl` as the only paths.** Two
  prefixes that the upstream's side does not have; an operator who wants
  `simple/` puts it into `publicUrl`.
- **Serving a file without a digest on first use alone.** A wrong first download
  stays on record, and nothing finds a truncated one.
- **Demanding a SHA-256.** It refuses an old mirror for nothing: every file
  measured on pypi.org has one.
- **`dist-info-metadata` in JSON too.** PEP 714 advises a server against the old
  name in JSON.
- **A higher limit for the HTML page,** or writing it while the JSON is read.
  The first multiplies the memory of every such fill. For the second,
  `project-status` comes after `files` and belongs in the head, and the last of
  two `files` counts. One project of 2,904 is above the limit, and only for
  clients that take no JSON.
- **Keeping the entries of a page instead of its bytes.** What objects take is
  only an estimate, so the bound would be one too, and the page would need a
  second reader. Looking a file up in the 9.9 MB of `pydantic-core` takes about
  20 ms.
- **Keeping a page for its `ttl`.** A file that is missing from it and a link
  that has moved would each need a second reading.
- **A copy of the upstream's page in the store, or a row in the database for
  each file.** The first ties a file to a mirror that may be down by then. The
  second takes 15,057 rows for `pydantic-core` and has to be cleaned up. p2
  keeps no checksums in memory
  ([ADR-36](#adr-36-p2-repositories-with-documents-packed-anew-and-checksums-from-the-stored-one)),
  since it reads them from a stored document in 55 ms; here each look-up would
  be a download.
- **Keeping pages of up to 32 MiB.** Of 2,904 pages that adds the one of
  `ddtrace`, and doubles the 256 MiB that 16 readings at once can hold.
- **One limit on the memory of all repositories together.** A busy one would
  push out the pages of the others, and pages that are being read come on top
  either way.
- **Refusing a limit above Java's heap.** One just below it fails as well, and
  the check would not see what look-ups and downloads take. `docs/deployment.md`
  says what to add up.
- **Comparing the directories with the page.** All spellings share one fill, so
  a wrong directory could leave a 404 for the right one. uv checks the hash in
  its lockfile.
- **Links below `-/files/` without a setting.** They would change the links in
  every new lockfile that uv writes without a proxy index, and Nucleus cannot
  know which index the clients name in `proxy-for`.
- **Reading the stored page for a file's link,** as an NVD feed's `.meta` is
  read
  ([ADR-31](#adr-31-nvd-feeds-cached-by-the-date-in-their-meta)). The stored
  page holds Nucleus's links, is larger than such a read allows, and could come
  from another mirror than the file.
- **Refusing relative links.** devpi's are relative unless it is started with
  `--absolute-urls`.
- **Refusing a long path early in `RequestPath.canonical`,** against a page
  whose own URL is long. It bounds nothing, and saves nothing where the URL is
  built to take long, since the links then come out short.
- **Naming a metadata file that Nucleus will refuse,** or serving one unchecked.
  pip fails the install on the first, and with the second Nucleus would vouch
  for what it never checked.
- **Reading the weights of `Accept`.** A parser with many branches for clients
  that both name JSON.
- **`<file>.metadata` as the cached path.** A deny rule covers whole segments,
  so one for the file would not cover it.
- **Refusing a page for one file name outside the grammar,** as ADR-30 refuses a
  document for one version. A document of npm names its versions in `dist-tags`
  and `time` as well; the entries of a page stand alone. `awswrangler`, the
  341st most downloaded project, has 36 wheels of 2019 with a comma in their
  names, the only names outside the grammar among those measured, and nothing of
  it could have been installed.
- **A comma in the grammar.** Some name is outside every grammar, so the rule
  for it is needed either way.

Consequences: an index that sends HTML alone cannot be an upstream
([#112](https://github.com/Carpenter-Softworks/Nucleus/issues/112)). Such are
pypiserver and Gitea, read in their source, and PyTorch's index, which answered
with HTML alone; Artifactory sends JSON only where that is switched on. An
upstream that sends JSON as `application/json` is refused.

Whoever controls a mirror's page supplies the digest and the file together, as
with npm. A new file costs the mirror's page once more if that is not in memory
any more, or is too large to keep: 31 MB for each file of `ddtrace`, and now and
then a request more, which finds out that it is too large. While the first
mirror serves pages but not their files, each file costs the page of both
mirrors, since one takes the place of the other. Nothing checks the fill's time
limit while that page is read, nor that of a fill that waits for it
([#101](https://github.com/Carpenter-Softworks/Nucleus/issues/101)). For a
minute, files are looked up in what the index said then. One that it has added
since is missing, one that it has removed can still be fetched, and a link that
has moved or expired fails. A 404 is remembered for another minute. A kept page
that is no JSON page is refused for its files for that minute, without asking
again. A fill that waits for a place to look a file up keeps its place for
downloads, and nothing checks its time limit then either. So a client that takes
all places for look-ups, as
[ADR-36](#adr-36-p2-repositories-with-documents-packed-anew-and-checksums-from-the-stored-one)
says, can also leave PyPI's upstreams without places for downloads. An answer
from memory also ends the pause of
[ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason),
so the next request for stale content can wait for a mirror that is still down.

Where `artifactBaseUrl` is set, each link of a JSON page is resolved against the
URL that answered the page, and a hostile mirror can redirect to one of 8 KiB
([ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to))
that is built to take long. A page of 1 MiB, full of short entries, then took 16
seconds of a processor, and 0.2 seconds with a short URL (measured on
2027-01-02, the worst of the shapes tried). That makes about eight minutes for a
page as large as that of `ddtrace`, and 70 for one of 256 MiB, the most that is
read. An interrupt ends it, and so do the two hours that a fill may take. As
many of them at once as there are processors can leave other requests no turn.

A page is fetched whole again after each `ttl`
([#79](https://github.com/Carpenter-Softworks/Nucleus/issues/79)), and once for
each representation that clients ask for. A refused page of which no copy may
stand in is downloaded again with every request for it. An HTML page takes up to
three times its size in memory while it is built, and more if the index sends
very long texts, which are read before they are refused. That of `ddtrace` does
not fit, so a client that takes only HTML gets a 502 for it
([#117](https://github.com/Carpenter-Softworks/Nucleus/issues/117)).

A file whose name is outside the grammar is missing from the page without an
error, and no line in the log says so. A client pinned to its version takes
another file of it, if need be the source distribution, which it then builds, or
finds no such version. An entry above 64 KiB refuses the JSON page alone; the
largest measured had 961 bytes. As on pypi.org, the HTML page has neither `size`
nor `upload-time`. Nor has it `alternate-locations` or `tracks` (PEP 708), which
pass in JSON. Signatures are not served, though `gpg-sig` passes, and
`provenance` still points at the upstream.

A deny rule needs the project's normalised name, and a version has no path of
its own: it takes a rule for each of its files. A rule with another spelling of
the project would cover nothing, and one whose second part does not end as an
archive or an installer does is mostly a version or a part of a name, which
cover nothing either: Nucleus starts with neither. A file with another ending,
which Nucleus serves, needs a rule for its project or its digest. After a change
of `publicUrl` or `artifactBaseUrl`, stored pages keep the old links until their
`ttl` is over, and for `maxStale` after that while the upstream is down. A
lockfile that holds links names Nucleus, unless uv wrote it through a proxy
index. A browser downloads the HTML page instead of showing it, for the headers
against active content
([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)).

Checked again on 2026-12-31: in the pages of the 400 most downloaded projects of
pypi.org, with 357,920 files, every file had a SHA-256 and an absolute link. 12
of 306,474 wheels named no digest of their metadata file, for which Nucleus's
page names none either. The installs that the guard asks for by hand were run
with pypi.org out of the clients' reach: pip 26.2.2 built two source
distributions, pip 22.1.2 installed from the HTML page, and `uv sync --locked`
worked with uv 0.14.0.

**Premise:** pip and uv ask for a file under the link in the page and for its
metadata under that link with `.metadata`, check both against the digests of the
page, and fail on a response that is cut off. With a proxy index, uv asks for a
file at the proxy's `artifact-base-url` followed by its path below the
`artifact-base-url` of the original index, and refuses a page's link outside the
proxy's.
**Guard:** watcher: `PypiIT` for the links, for the digests and for a response
that is cut off, the last two of a wheel and of its metadata file, with one
version of each client
([ADR-32](#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)).
For the digests the clients ask the upstream itself, since Nucleus lets no whole
file with a wrong byte through. `PypiIT` also locks and installs through a proxy
index, which uv calls experimental, and expects uv to refuse a file that is
linked outside its `artifact-base-url`. Before a new major version of pip or a
new minor version of uv is supported, run it with that version, and by hand an
install with a client that takes the HTML page, one from a source distribution,
and `uv sync --locked`.

## ADR-35: OCI images, pulled by tag and digest

**Status:** Accepted
**Date:** 2026-12-27 (embedded configurations decided: 2026-12-31, recorded in
the index: 2027-01-01; manifests hidden in blobs: 2027-01-01)

Context: a container client can ask a registry for `/v2/` first. It asks for a
manifest by tag or by digest, and then for what that manifest names, each by its
digest ([#17](https://github.com/Carpenter-Softworks/Nucleus/issues/17)). A
digest fixes content; only a tag can change. Most registries answer that first
request with a challenge for a Bearer token: seven of the eight that were asked
on 2026-12-27. The clients were run against Nucleus a day later
([ADR-32](#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)).
No valid login was tried at a registry
([#143](https://github.com/Carpenter-Softworks/Nucleus/issues/143)).

Decision:

- **Served** are `/v2/`, manifests by tag and by digest, and blobs by digest:
  `<name>/manifests/<tag or digest>` and `<name>/blobs/<digest>`, with names and
  tags as the specification writes them and digests as `sha256:` or `sha512:`
  with lower-case hex. Everything else gets a 404 without asking the upstream:
  lists of tags, the catalogue and the referrers API.
- **The repository's path follows `/v2/`.** The path of `publicUrl` is the start
  of the image name, as in `oci.example.org/ghcr.io/owner/image`, so clients
  ask below `/v2/ghcr.io/`. Repositories of other formats may share the host. A
  `publicUrl` on top of `/v2/` on a host with an OCI repository stops the start,
  since requests for images arrive there.
- **The name goes to the upstream as the client sent it.** `library/` is never
  added: on 2026-12-27 Docker Hub, asked with a token for each name, answered
  `library/nginx` with a 200 and `nginx` with a 401.
- **One representation.** Nucleus asks for an index or an image manifest, in the
  OCI and in the Docker form, and serves what comes, with its content type,
  whatever the client's `Accept` names. Any other type is refused.
- **A manifest is read whole inside the fill**, to its end and at most 1 MiB,
  with the JSON reader of
  [ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits),
  and is passed on byte for byte. What that reader refuses is a security event.
  None of it is sent before it is stored, so its digest is known when the
  response begins.
- **A tag** is content that can change, with the repository's `ttl`, `maxStale`
  and `whenRemoved`
  ([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)),
  and its entry holds the manifest. It is `UNVERIFIED`
  ([ADR-18](#adr-18-a-minimum-verification-level-per-kind-of-content)): what an
  upstream sends with a body does not vouch for it
  ([ADR-25](#adr-25-maven-releases-checked-by-the-checksum-files-of-their-mirror)).
  While the first mirror cannot be reached, a later one decides what a tag is,
  and the log names it. **Content by digest** is checked against the digest in
  its path, `VERIFIED` and immutable, and records its first use
  ([ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename)).
- **`Docker-Content-Digest`** is the digest that the client asked for, or for a
  tag the SHA-256 that Nucleus computed of what it stored. The upstream's field
  is not passed on.
- **Refusals** of an OCI repository with 401, 403 and 404 carry the
  specification's JSON errors. `FillResponder.send` takes the text of its own
  refusals, and the field made from the digest, from the `Dialect` of the
  format.
- **A manifest that names URLs for its content** is refused: one with a member
  `urls`, at any depth and in any case. Such a layer would be fetched from
  elsewhere, past the cache, the deny rules
  ([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)) and
  the log.
- **A manifest that embeds content** is refused too: one with a member `data`,
  at any depth and in any case, whose value is not the string `e30=`, the Base64
  of the empty object that artifacts without a configuration carry. By their
  sources, containerd and crane take what a descriptor embeds there without a
  request. An index could so carry a manifest with `urls`, or one that
  `deniedDigests` names, and Nucleus would see a string.
- **An embedded configuration passes**
  ([#163](https://github.com/Carpenter-Softworks/Nucleus/issues/163)): a member
  `data` of the root's `config` in an image manifest, if that `config` has the
  media type of an image configuration, OCI's or Docker's, if the bytes in
  `data` have the digest and the size that stand beside it, if no rule in
  `deniedDigests` names their SHA-256, and if they pass the check of blobs
  below. `config` and each member that this looks at has to be there once,
  whatever the case of its name. An embedded one with the media type of a
  manifest is refused: by its source, containerd reads it as a manifest and
  fetches what that names. Docker's official `debian` images embed their
  configuration.
- **The index records the SHA-256 of an embedded configuration** with the entry
  of its manifest, and the store compares it with `deniedDigests` wherever it
  compares the manifest's own. So a rule also refuses a manifest that was stored
  before the rule was written, with a 403 as for all denied content. The digest
  of its configuration is what docker's older image store calls the ID of an
  image, so it is a likely thing to deny.
- **A blob that holds the `urls` or the `data` of a manifest** is refused
  ([#178](https://github.com/Carpenter-Softworks/Nucleus/issues/178)).
  containerd keeps content by its digest alone and reads it as whatever the next
  descriptor says. So an image can bring a manifest in as its configuration or
  as a layer, and an index can then name it as a manifest, for which containerd
  does not ask Nucleus again. A blob that is a JSON object may therefore have no
  member `urls`, and no `data` other than `e30=`, directly in the root's
  `config`, `layers` or `manifests` or in an entry of a list there, whatever the
  case of these names: containerd takes either from nowhere else. An embedded
  configuration is read for the same. A blob is passed on byte for byte. One
  that shows within its first 8 KiB that it is no JSON object is not read as
  JSON.
- **Nothing of a blob that can begin a manifest is sent before it is verified**,
  the way of
  [ADR-11](#adr-11-the-fill-mechanism-hold-back-and-abort-with-a-length-on-every-response)
  for clients that keep what they got of a download that broke off. Its first
  byte decides that: a brace or white space. containerd takes up a download
  where it broke off and keeps what has the right size and digest in the end. So
  a registry could send the beginning of a manifest in one answer and the rest
  in another that does not begin like one, which Nucleus would not read.
- **A blob or an embedded configuration that begins like a JSON object and that
  Nucleus cannot read** is refused too. containerd reads some that the `parse`
  package does not
  ([ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)),
  those with invalid UTF-8 or deeper nesting for example.
- **The referrers API is not served**
  ([#102](https://github.com/Carpenter-Softworks/Nucleus/issues/102)). By the
  specification, a client that gets a 404 there asks for the tag `sha256-<hex>`
  instead, which is a tag like any other.
- **A token for the upstream.** If a mirror's own host answers 401 with a Bearer
  challenge, Nucleus asks for a token that pulls this one image
  (`repository:<name>:pull`), whatever scope the challenge names, and sends the
  request once more with it. A second 401 is the answer. The token goes where
  the login may go, never to a download host.
- **The token service** is asked with a GET, at one host: the upstream's
  `tokenHost`, by default the host and port of its `url`, `auth.docker.io` for
  Docker Hub and `gitlab.com` for `registry.gitlab.com`. A login in
  `credentials` goes there too. A realm at any other host, or one with a query,
  which could name a scope of the registry's choice, gets no connection, and an
  answer that came after a redirect to another host is not used; both are
  security events.
- **A failure of the token service counts as the mirror's**: no answer, a 5xx or
  a 429 lead to the next mirror and permit a stale copy
  ([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).
  An answer that breaks off permits one too. Anything else does neither, a 200
  without a usable token included, and no status says that the content is gone.
- **A token is used again** for the same mirror, scope and challenge, for the
  time that the token service says, but at least a minute and at most an hour.
  It is held in memory alone, at most 256 per mirror, and fills that need the
  same one share its fetch.
- **`readsOnlyPublic`** in an upstream's `credentials` is the operator's
  declaration that the login reads only what everyone can. If every login of a
  repository has it, the repository may be `anonymous`
  ([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)).
- **`/v2/`** asks for a login if any OCI repository on the host needs a token,
  and answers 200 to a token that opens one of those and 403 to any other valid
  one. If all are anonymous, it is a 200 for everyone. It gives no grant: each
  repository still asks for itself.

Rejected:

- **A tag that points to a digest**, with the manifest stored once. A tag that
  is not stored would cost two requests instead of one, a new pointer whose
  manifest cannot be fetched would fail where the old manifest could stand in,
  and what it saves, the download of a manifest that did not change, a refresh
  with a condition saves too
  ([#79](https://github.com/Carpenter-Softworks/Nucleus/issues/79)).
- **The upstream's `Docker-Content-Digest` as the check of a tag.** It arrives
  with the body it would vouch for.
- **A representation per `Accept`**, as for npm's metadata
  ([ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)).
  Two entries and two digests for one tag, for clients that nobody named. Nor a
  404 for a client whose `Accept` leaves the stored type out: that would be
  decided after the fill.
- **An endpoint class of its own for `/v2/`.** It would be matched by the raw
  path, not by the one that `PathFilter` checked.
- **The token flow inside the client, for every format.** It would have to trust
  the scope of the challenge. On 2026-12-27 that of `ghcr.io` named the image
  asked for, but `user/image` when the request had a made-up login. Nor inside
  the adapter, for which `Mirror` would have to send any header that it is
  given.
- **A URL for the token service** in the configuration. The challenge names the
  rest. Nor the hosts of `allowedHosts`: a list for downloads would then decide
  where a login goes, and one written without the token service would end
  tokens.
- **A token from any realm, if no login is sent.** An upstream would then choose
  whom Nucleus asks, and an operator who adds a login later would find that
  pulls stop.
- **No open repository with a login**, as before. An open mirror of Docker Hub
  would have to run without one, at the limit for anonymous clients. Nor asking
  without the login first: a second request for each file.
- **A 200 at `/v2/` for everyone.** Some clients ask there first, and
  are understood to send no login then. Nor refusing a host with open and
  restricted repositories at the start: clients with a login can use it.
- **A 404 for an image that a registry answers with 401.** A login that stopped
  working would look like a removal and delete stored tags.
- **Only OCI repositories on a host with one.** Nothing needs it once the paths
  on top of `/v2/` are refused.
- **Passing a manifest with external URLs on**, or fetching those layers through
  Nucleus. Clients ask such a URL themselves.
- **Decoding all embedded content and checking it** like a manifest of its own,
  or only documenting it. The first refuses fewer images, for documents within
  documents that need limits and digest rules of their own; the second leaves a
  way past the deny rules open that no log shows.
- **Comparing an embedded configuration with the rules at the download alone.**
  It needs no column in the index, but a rule written later would not reach a
  stored manifest. Nor reading the stored manifest again with each request: the
  adapter would apply a rule, which is the store's to do
  ([ADR-24](#adr-24-deny-rules-are-applied-by-the-store-and-remove-nothing)).
- **Refusing the media type of a manifest in `layers`**, instead of reading
  blobs. An index can name the hidden manifest too, in a second pull or, below
  another index, in the same one.
- **Refusing `urls` and `data` anywhere in a blob.** The provenance that
  BuildKit attaches to an image has a `data`, and a label can have either name.
- **Reading only blobs small enough to be a manifest.** containerd used a hidden
  one of 3 MiB.
- **Sending a JSON blob while it arrives**, all but the part that it is refused
  for. containerd put a hidden manifest together from two answers of a made-up
  registry (tried on 2027-01-01).
- **Deleting what was stored before it was read for this**, with a migration.
  Nucleus had no release then, and a client that pulled such a blob has it
  anyway.
- **The referrers API as content that can change.** Its answer can come in
  pages, of which only the first would be cached. Nor an empty list: it would
  call a signed image unsigned.
- **Content by digest without a first use**, kept as Maven's checksum files are.
  The digest already fixes it, but a stored blob that a digest rule names would
  then be asked for upstream with every request, instead of being refused at
  once.

Consequences: on 2026-12-27 `mcr.microsoft.com`, `quay.io` and `registry.k8s.io`
served the manifest of a public image to `curl` without a token. Docker Hub,
`ghcr.io`, `public.ecr.aws` and `registry.gitlab.com` did it with an anonymous
token for the scope that Nucleus names; the last has them made at `gitlab.com`.
A registry is not served if its token service wants a scope of another form, if
its realm has a query, or if it names a scheme without parameters before the
Bearer challenge.

Docker Hub and `quay.io` answer 401 also for an image that they do not have,
with a token too, and `ghcr.io`'s token service a 403. So clients get a 502 for
it, `whenRemoved` does not apply, and each such request costs up to three
requests to the registry and its token service. A login that was withdrawn works
until its tokens expire or Nucleus restarts. A cached token that a registry
refuses with a 403, or with a 401 without a Bearer challenge, is sent until then
too. A refused realm asks no later mirror and permits no stale copy, so a
registry that moves its token service stops its pulls, stored tags past their
`ttl` included, until `tokenHost` follows. A fill can wait for up to three
requests to each mirror before its first byte, each with the limits of
[ADR-21](#adr-21-one-client-for-upstream-fetches-checking-the-address-it-connects-to),
and holds its place meanwhile, as
[#101](https://github.com/Carpenter-Softworks/Nucleus/issues/101) has it for
npm. The login also goes to the registry itself, with each request for which
Nucleus holds no token. `tokenHost` and `readsOnlyPublic` are no part of the
upstream's identity, so stored content stays when they change. Nucleus takes the
operator's word for `readsOnlyPublic`, also after the secret behind it was
replaced by one that reads more.

`mcr.microsoft.com` sent the download of a blob to a host of the region, which
an operator lists in `allowedHosts`, as the two of `registry.k8s.io` are. Those
of `public.ecr.aws` and `registry.gitlab.com` are defaults, from one pull each.
ECR's is a generated name of a CDN. When one changes, blobs of that registry get
a 502 until the operator lists the new host. On 2026-12-31 all defaults for
registries, `tokenHost` included, were still right.

A client's HEAD of a tag costs the upstream nothing while the tag is fresh, and
one GET of the manifest once it is older than `ttl`. Docker Hub counts that GET
as a pull: on 2026-12-27, for a client without a login, a GET of a manifest took
one of 100 an hour, and neither a HEAD nor a GET answered with a 304 took any.
So a tag in steady use costs six pulls an hour at the default `ttl`, where the
client's own HEAD would cost none. A longer `ttl` lowers that, which is why the
example configuration sets an hour for Docker Hub, and a refresh with a
condition would end it. A tag and the digest it stands for are two entries, so a
client that asks for a tag and then for its digest makes Nucleus fetch that
manifest twice, and while the registry is down it gets a 502 for a digest that
nobody asked for before. A manifest asked for by a digest in `deniedDigests` is
read before it is refused, and is a 502 instead of a 403 if it would not be
served anyway.

Images of schema 1 are refused, and so is every image with a layer by URL, which
some Windows base images are understood to have, and every image with a member
`data` that is neither `e30=` nor its own configuration. Counted on 2026-12-31
in Docker's official images and in more than 50 of other registries, seven tags
of Windows base images among them: none had `urls`, and only `debian` had a
`data` other than `e30=`, in each of 15 tags. Where it was looked at, in three
of them, it was the image's configuration. `urls` refuses a manifest wherever it
is, and such a `data` wherever else it is, also inside an annotation. A rule in
`deniedPaths` for the blob of a configuration does not reach an embedded one,
which containerd and crane do not ask for. The `mediaType` in a document is not
compared with its content type; by digest, a wrong type stays until the entry is
evicted or deleted. A manifest above 1 MiB is not served, though the
specification expects registries to take pushes of at least 4 MB. A rule in
`deniedPaths` for an image also covers the images whose names begin with it and
a slash. The first-use history grows by a row for each name and digest, and
clients choose the names: on 2026-12-27 `quay.io`, `mcr.microsoft.com` and
`registry.k8s.io` did not answer a made-up name with a blob that they have, and
no other registry was asked. The name follows the upstream's URL and `v2/`
directly, so where a registry's images lie below a path after its own `/v2/`,
clients write that path into the image name.

What is looked for in a blob follows how containerd reads a manifest. On
2027-01-01 the one in Docker 29.10.2, asked with `ctr content fetch`, fetched a
layer from another host for each of eleven ways to hide a manifest, past
Nucleus: as a configuration, a layer or embedded, over one pull and over two,
and with white space, invalid UTF-8 or unusual spellings among them. docker
itself stopped the two pulls that were tried with it; podman, crane, `ctr images
pull` and Kubernetes were not tried. Of 161 JSON blobs of 21 public images,
their signatures and attestations included, Nucleus refused none on the same
day, and 28 have a `data` in another place. A refused blob is a 502 at any size.
The first client waits until Nucleus has all of a JSON blob, and a HEAD of one
that is not stored downloads it. The largest found had 4.9 MB.

A harmless blob is refused too if it begins like a JSON object and is not
well-formed or passes a limit of the `parse` package, or if it is no image's and
has a `data` in such a place, as in `{"layers":[{"data":[1]}]}`. A signature
with its content in it is one long string, so an SBOM of more than about 12 MiB
that is signed in this way is refused. No setting lets any of them through. What
was stored before Nucleus read it for this, blobs and manifests with an embedded
configuration, is not looked at again.

A tag whose new manifest is refused, also one from a later mirror, goes on
giving the old one for as long as that may stand in, as for all content that can
change
([ADR-23](#adr-23-a-stored-copy-stands-in-when-a-refresh-fails-for-a-passing-reason)).

By their source, docker's older image store, podman and crane ask `/v2/` first,
and containerd and docker's new store never do for a pull. On a host with open
and restricted repositories, only the older store stops there without a login,
and so does not read the open ones either. The others ask for the image all the
same. So `docs/operations.md` advises a host for each kind where docker's older
store is in use.

After a refusal with a 401 or a 403, a client that is set up with Nucleus as a
mirror goes on to the registry itself. By the clients' source, a 5xx or no
answer has the same effect. docker does so with both stores, containerd with a
`host` and podman with a `registry.mirror`. With Nucleus in the place of the
registry, as `server` for containerd and as `location` for podman, a denied
image stayed out. `docs/operations.md` names these set-ups, and a firewall as
the second line. docker's new store can have Nucleus in that place too, which
was tried once and has no test
([#141](https://github.com/Carpenter-Softworks/Nucleus/issues/141)). docker's
`registry-mirrors` offers no such place, and its new store sends a mirror no
login, so a mirror of Docker Hub has to be `anonymous`. The older store sends it
the login for Docker Hub, which Nucleus refuses without logging it.

A layer that breaks off while Nucleus fetches it is sent whole to a client that
asks for the rest
([ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content)). docker and
containerd take it, the older store with a third request. podman fails for it,
and crane does not ask again: they need a second pull. skopeo reads registries
with podman's library, and this was not tried with it.

**Premise:** docker, containerd, podman, crane and skopeo check what they get
against the digest they asked for, treat a response that is cut off as failed,
and accept all four media types whatever they asked for. containerd also takes
up a download where it broke off. It takes descriptors from content that it
holds only out of the root's `config`, `layers` and `manifests`, uses `urls` and
`data` of no others, and reads them as Go's `encoding/json` does (read in the
source of 2.4.3). Docker Hub, `ghcr.io` and `quay.io` answer a request that
needs a token with a 401 and a Bearer challenge at the default `tokenHost`, also
one with a Basic login (measured with a made-up one). `public.ecr.aws` and
`registry.gitlab.com` do so for one without a login.
**Guard:** watcher: `OciIT` and `OciMirrorIT` for docker, containerd, podman and
crane, with images of the OCI types, and `OciIT` with Docker's own types too.
They see the digest check with a layer alone. `OciIT` also shows that containerd
still uses a hidden manifest, but not whether it takes descriptors from another
place too: before a newer containerd, which a newer Docker image brings, read
`Children` in its `core/images/image.go` and each use of `URLs` and `Data`.
skopeo was run by hand on 2026-12-28 and has no watcher, so the README does not
name it. For the registries, the two commands under "Container images" in
`docs/operations.md`, by hand before the defaults in `TokenHosts` change. They
send no login, so nothing watches that part.

## ADR-36: p2 repositories, with documents packed anew and checksums from the stored one

**Status:** Accepted
**Date:** 2026-12-27 (more sites read, a feature installed: 2026-12-31; the
limit for a location, and the setting for look-ups: 2027-01-02)

Context: a p2 repository describes itself in documents that a client finds by
trying names: `p2.index`, then `content` and `artifacts` as `.xml.xz`, `.jar` or
`.xml`, or their composite forms, which list child repositories. These documents
name locations that a client then contacts by itself: children, referenced
repositories, a list of mirrors, a statistics address. The `artifacts` document
names each artifact's checksums. Measured on 2026-12-27 in seven public
repositories: every one that offers XZ also offers the same XML in a JAR, all
have the same three mapping rules, and each of 6,938 artifacts has a SHA-256.

Decision:

- **A configured repository is a tree.** p2 repositories lie at any depth below
  its `publicUrl`. No directory may be named `-`.
- **Every document is served in one form, a JAR that Nucleus packs.** It is made
  from the upstream's `.jar`, or from its `.xml` where the same mirror answers
  with another status than 200, 5xx or 429, rewritten while the fill reads it,
  and stored without a digest, `UNVERIFIED`. A mirror lacks it only if it says
  so of both, since an expired login can hide one. `p2.index` is passed on
  unchanged, `UNVERIFIED` too. `.xml` and `.xml.xz` get a 404 without a request
  upstream, after which a client tries the next form.
- **Locations stay inside.** One that the upstream URL of a configured p2
  repository covers becomes an address below that repository's `publicUrl`. The
  repository that serves the document comes first, then the others in the order
  of the configuration. A query, a fragment or a user name leaves a location
  uncovered, and so does a character that needs an escape, or a segment `-`,
  after the upstream's URL. A composite child that none covers becomes an
  address below `<publicUrl>-/outside/` that names its host and answers with a
  404. A reference that none covers, `p2.mirrorsURL`, `p2.mirrorsBaseURL`,
  `p2.statsURI`, `artifact.reference`, `p2.blobstore.name` and all mapping rules
  whose output does not start with `${repoUrl}/` are left out. For a reference
  or a rule that was left out, Nucleus logs the host, the same text at most once
  an hour for each repository.
- **A location above 8 KiB counts as one that names nothing,** not even a host:
  a child then becomes `<publicUrl>-/outside/no-host/`, and the log line for a
  reference or a mapping rule says that it names no host. The time to resolve
  one can grow with the square of its length, and no interrupt ends it: on
  2027-01-02 one of 1,000,000 characters, built for that, took 6 to 13 seconds,
  and a document has room for more than a hundred.
- **Edits go by the element's name at any depth,** and a document with a prefix
  in a name is refused: p2's parser compares local names, trims attribute values
  and loses its place inside a `<child>`.
- **An artifact** is asked for at `plugins/<id>_<version>.jar`,
  `features/<id>_<version>.jar` or `binary/<id>_<version>` and cached under
  `<kind>/<id>/<version>`, with `/-/<directory>` after it below the root. The
  split is unique, since a version's qualifier holds no dot. It is immutable,
  and its first use is recorded.
- **Its checksums are those of the stored `artifacts` document** of its
  directory, read on the request's own thread, and only when the artifact is not
  stored. It is read before the fill, since a fill must not read the cache: that
  is why
  [ADR-30](#adr-30-npm-packages-with-rewritten-metadata-and-tarballs-keyed-by-version)
  rejected this for npm. At most `limits.lookUps` of these look-ups run at once,
  by default half as many as there are processors, and at least one. That is for
  all repositories together, with those in the pages of
  [ADR-34](#adr-34-pypi-indexes-asked-for-json-alone-with-pages-that-nucleus-writes)
  and with the indexes of
  [ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass):
  each keeps a processor busy, and without a bound some dozens of them would
  leave no other request a turn. SHA-256 and SHA-512 are passed on where
  present, else SHA-1, else MD5. An artifact that the document does not list, or
  lists only in a packed form, gets a 404. One without a usable checksum is
  refused with a 502 and a security event.
- **No XZ, and no `Last-Modified`**
  ([ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content)).

Rejected:

- **A reader for XZ.** The JDK has none. A library would serve only an upstream
  that offers XZ alone, of which none was found. There is a library since
  [ADR-38](#adr-38-apt-repositories-with-checksums-recorded-from-the-indexes-that-pass),
  and this reason still holds.
- **Serving each form that the upstream's `p2.index` names.** Whether a document
  needs a change is known only at its end, so every form would have to be
  unpacked and packed again, XZ included.
- **Passing an upstream's archive on.** A client can find entries in it that the
  reader did not see
  ([ADR-28](#adr-28-one-place-that-reads-xml-json-and-archives-with-fixed-limits)).
- **The checksums from the mirror, for every fill.** 500 new artifacts of the
  largest repository measured would fetch its document of 2.5 MB 500 times.
- **An index of checksums in memory.** One look-up in the largest document, 7.8
  MB of XML with 4,887 artifacts, took about 55 ms, and 200 ms the first time.
- **A limit on the look-ups of each format.** Together they could take every
  processor.
- **A share of the processors as the setting.** The default already is a share.
  With 4 processors, 50% and 74% both make two, and the file would not say which
  number applies.
- **Storing an artifact without a checksum,** with its first use recorded. A
  mirror that leaves the checksums out would pass.
- **The directory first in an artifact's path,** or the request path as it is. A
  bundle would need a deny entry for each directory that holds it.
- **Leaving out a child that no upstream covers,** or refusing its composite.
  The first hides that the repository is incomplete. The second lets one child
  disable all.
- **A dead address for a reference too.** Clients can save a reference as an
  update site, or fail for one that they never needed.
- **Rewriting `addRepository` instructions.** They would write Nucleus's address
  into what is installed, and into products built through it.
- **A `Last-Modified` from the document's `p2.timestamp`.** p2 tests the date
  for equality only, so changed bytes under an unchanged timestamp would stay in
  a client's cache.

Consequences: an upstream that offers a document as XZ alone is not served. p2's
own transport goes by `Last-Modified` alone. So it downloads the documents from
Nucleus on every load, 2.5 MB to list the release train of 2026-12, although it
keeps copies, and logs a warning for each. Tycho, by its source, keeps them by
`ETag`. It also asks Maven repositories first for a bundle whose Maven
coordinates and repository the document names, so a deny rule for p2 does not
cover that (`TychoIT` tests it). A deny rule on a directory covers its
documents, and so the artifacts that are not stored yet, but not stored ones. A
feature, a binary and a source bundle each have an id of their own. A document
and the upstream can disagree for a `ttl`: a file that the upstream replaced is
refused until the document is fetched again, and one that left the document gets
a 404 unless it is stored. A version republished with other bytes fails at the
client's own check while Nucleus still holds the old bytes, and Nucleus logs
nothing. Each request for an artifact that is not stored costs one read of its
directory's document. One client can take all places for these reads, which
delays new p2 artifacts, new files of PyPI and apt indexes for the others, and
each request that waits holds one of the 1024 places for readers until its
client leaves. The look-up of a client that left ends at its first read. A
hostile document can keep a processor busy while it is rewritten, and an
interrupt may not end that. One full of locations at the limit of 8 KiB, each
built to take long, takes 7 to 14 seconds (measured on 2027-01-02). One full of
short locations, in a directory with a path of 980 characters, takes about four
minutes (calculated from 300,000 of them, which took 12 seconds). As many of
them at once as there are processors leave no other request a turn. An installed
Eclipse looks for updates at the original site, and the statistics host no
longer hears of downloads. Clients of one repository can see the `publicUrl` of
another. Metadata has no digest, so a mirror that lies in a document is
believed, as with Maven's. An update of the JDK can bring another zlib, which
packs the same document into other bytes. Only artifacts at the three default
paths with a version of three numbers, with or without a qualifier, are served.
PyDev's site keeps all its artifacts in one directory, since it is hosted as a
GitHub release, which has no folders: none of them is served
([#164](https://github.com/Carpenter-Softworks/Nucleus/issues/164)).

Read on 2026-12-31: 32 update sites with 10,823 artifacts. Each has its
documents as a JAR or as plain XML, and every id and version fits the paths
above. PyDev's is the only one whose mapping rules lead elsewhere. 50 artifacts
of three sites have no checksum and are refused, among them both of the Eclipse
Color Theme. On the same day the p2 director of Eclipse 4.42 installed a feature
and a binary through Nucleus. The 29 files of its features and plugins were the
same as after a direct install.

**Premise:** p2 goes on to the next form after a 404 for `.xml.xz`, asks for
artifacts at the paths above, and treats a response that is cut off as a failed
download.
**Guard:** watcher: `P2DirectorIT`, which runs the p2 director against the
packaged application in `make e2e`
([ADR-32](#adr-32-end-to-end-tests-with-real-clients-in-a-network-without-a-way-out)).
It installs a bundle only: before a new major version of p2 is supported, this
test runs it and a feature and a binary are installed by hand.

## ADR-37: The web UI, behind a login that the proxy proves

**Status:** Accepted
**Date:** 2026-12-27 (checked behind Traefik too: 2026-12-31)

Context: the UI
([#20](https://github.com/Carpenter-Softworks/Nucleus/issues/20)) has a host of
its own, and the TLS proxy asks for the login there
([ADR-26](#adr-26-access-per-repository-with-tokens-from-the-configuration-file)).
Nucleus knows that host only from `Host`. A server block without a login that
takes requests for any host can pass on the UI's `Host` and any header that a
client sends. The catch-all of the example got it as `<ui.host>:443[`: Caddy
does not know that name, and Quarkus reads it as the UI's. No identity reaches
Nucleus, so everyone who passes the login sees the same.

Decision:

- **The UI** is the section `ui` of the configuration file: `host`, which no
  `publicUrl` may use, whatever its port, and `proofSha256`. Without the section
  there is no UI, and its host gets a 421 like any unknown one.
- **The proof** is a random value, `nucleus_ui_` and 64 hex digits. The proxy
  sends it in the header `Nucleus-UI-Proof`, only from the site that asks for
  the login, and removes `Authorization` there. Every other site removes the
  header, and the example's catch-all refuses a malformed `Host`. Nucleus holds
  the proof's SHA-256 alone and compares as it does for tokens. A GET or HEAD
  for the UI's host without exactly one valid proof gets a 403 and a line in the
  log, which never holds the value. A path, a query or a method that every host
  refuses is refused before that, as on every host. By their form, a token is
  never taken for a proof, nor a proof for a token.
- **Every page and the stylesheet** are answered by the one REST endpoint, which
  hands a request for the UI's host on before it looks for a repository. Nothing
  is a static resource and no code defines a route: both would skip the checks
  of `Host` and of the path. One test bans routes, and another looks for static
  resources in the packaged application.
- **The UI shows** what the configuration and the index hold of every
  repository, those that need a token included: paths, sizes, digests, levels
  and times. It never sends cached content and never links to it. An entry that
  a deny rule covers is shown and marked. The stored identity of an upstream is
  never shown.
- **SQL** stays in `app.store`, which a test checks. The UI reads through
  `Catalog`, which marks what a deny rule covers.
- **Reads of the index** are bounded, so that showing it does not take the
  database from downloads: ten seconds for each statement and two at once. A
  third fails at once, and the page is then a 503.
- **Pages have no script.** Their policy allows nothing but the UI's own
  stylesheet: `default-src 'none'; style-src 'self'; base-uri 'none';
  form-action 'none'; frame-ancestors 'none'`.
- **Upstream health** is what the requests of clients showed: when a mirror last
  answered, and when and how it last failed. It is kept in memory.

Rejected:

- **The presence of a header.** A client can send it through a block without a
  login.
- **A listener of its own.** Quarkus has one plain port for REST endpoints. Its
  TLS port needs certificates between the proxy and Nucleus
  ([ADR-12](#adr-12-serving-cache-hits-project-range-code-no-pathpart-over-http2-tls-at-a-reverse-proxy)).
  A domain socket needs a volume that the proxy shares, loses the client's
  address, and needs code that reads the local address
  ([ADR-10](#adr-10-the-threading-model-blocking-code-on-virtual-threads)).
- **The proof itself in Nucleus,** from an environment variable or a file. One
  value would do for both ends, but Nucleus would hold a secret.
- **A resource class of its own.** Paths are not per host, so its `browse` would
  take a package of that name on every repository's host.
- **Static resources.** They skip the checks of `Host` and of the path on every
  host.
- **Totals only for repositories that need a token.** The UI would be blind
  where nothing else shows what is cached.
- **Sending cached content, or linking to it.** Sending would turn the login
  into access to a repository, can start a fill, and puts cached content into
  the UI's origin
  ([ADR-7](#adr-7-qute-and-vanilla-javascript-instead-of-vaadin)). A link needs
  the client's URL, which only Maven's cache path is.
- **A script.** No page needs one. The first that does adds `script-src 'self'`.
- **A read-only database role for the UI.** It needs a role, a password and a
  second pool, where Nucleus is the database's superuser
  ([ADR-27](#adr-27-the-single-node-baseline-behind-a-replaceable-tls-proxy-without-a-health-endpoint)).
- **An index for the listing,** on
  `(repository, upstream, path COLLATE "C")`. With a million entries in one
  repository, the first level took 1.4 to 3.3 seconds with and without it, since
  it reads every entry. Only a deep level gained, from 49 ms to under 1 ms, and
  every publication would pay for it.
- **Asking upstreams for their health.** It would spend the operator's login and
  the upstream's rate limit on requests that no client made.
- **Store usage from the store's own counters.** They are behind a lock that an
  eviction can hold for minutes.

Consequences: whoever passes the login learns the paths, sizes and digests of
everything cached, also in repositories that need a token, and so does whoever
gets the proof and reaches Nucleus past the login, through a site that passes
the header on or from the proxy's network. Neither gets a byte. Caddy sets no
limit on guesses at the login, so the password is a random one, and each guess
costs the proxy CPU time. A proof is replaced at both ends, with a restart of
both. Health is lost at a restart, says nothing about a mirror that nobody
asked, and counts a 404 and a refused login as answers, but a refusal by a
registry's token service as a failure. A listing reads the rows of one
repository, and the page about the cache reads those of all. Another site can
make the browser of somebody who is logged in run such a read; it gets nothing
back, and the limits above bound what it costs. `quarkus-qute` brings one more
build extension that only the project's own list of checksums covers
([ADR-14](#adr-14-dependency-closure-verified-by-checksum-in-ci-and-release-builds)).

Checked on 2026-12-31 behind the example's Caddy and behind Traefik 3.8.3, set
up as `docs/deployment.md` says: without the login, a request with a made-up
proof got a 401, and a malformed `Host` never reached Nucleus. With the login
the page came, and a made-up proof sent past the proxy got a 403. Behind
Traefik, the real proof without the login got a 401 too, and the console of a
browser stayed empty on the three main pages. Whoever can open Traefik's
dashboard or its API, or see its log at the level `DEBUG` or the labels of the
container, reads the proof there, and the hash of the password.

**Premise:** only the proxy and the operator know the proof, and the proxy sends
it only from a site that asks for a login.
**Guard:** watcher: the checks of the UI in `docs/deployment.md`, run after
every change in `deploy/` or to the proxy's sites, and after every devkit bump.
That no other site sends the proof is seen only by reading those sites.

## ADR-38: apt repositories, with checksums recorded from the indexes that pass

**Status:** Accepted
**Date:** 2026-12-28 (SHA-512 and more archives: 2026-12-31; the setting for
look-ups: 2027-01-02)

Context: an apt client fetches `InRelease`, which is signed and lists the
SHA-256 of every index. From there it fetches `Packages`, which lists the
SHA-256 of every `.deb`, and then the `.deb` files
([#26](https://github.com/Carpenter-Softworks/Nucleus/issues/26)). It checks
each step itself. A request for a `.deb` names neither the suite nor the index,
so Nucleus cannot tell from it which digest the file must have. After an
unchanged `InRelease`, apt does not ask for `Packages` again. Measured on
2026-12-28 in 16 public repositories: all have an `InRelease`, of at most 256
KB, and each of 297,414 packages has a SHA-256. Debian offers the indexes of its
updates and security suites as XZ alone. Of 51 archives read on 2026-12-31, one
`Packages` each, every one of 51,547 packages has a SHA-256 too. Two other
archives differ: the `InRelease` of NVIDIA's container toolkit names SHA-512
alone, and Jenkins has a `Release` with `Release.gpg` instead of an `InRelease`.

Decision:

- **Served are** `InRelease`, every file that it lists, the same files under
  `by-hash`, and `*.deb` in any directory, for suites below `dists/` and for
  flat repositories.
- **`InRelease` can change** and nothing vouches for it, so it is `UNVERIFIED`.
  A fill reads it whole and refuses what is not a clearsigned text with a
  `SHA256` or a `SHA512` section, such as a web page. Where it has both, only
  the SHA-256 counts. Nucleus does not check the signature.
- **An index never changes.** It is cached by its hash, also when it is asked
  for by name: Nucleus looks the name up in the stored `InRelease`. So a name
  and the hash found there share one entry. They are two paths upstream, and apt
  asks for the name after a 404 for the hash, so a 404 of an index is not
  remembered. If the upstream declares another length than `InRelease` names, it
  has moved on, and that is no security event. Another hash is one.
- **The digest of a `.deb` comes from a `Packages` that passed.** Before Nucleus
  first sends one, it reads it from the cache and records the digest of each
  file in PostgreSQL. Below `dists/`, one that is asked for by its hash is read
  only in a directory `binary-*`. A `.deb` with such a digest is checked against
  it, never changes, and its first use is recorded. Several digests for one file
  are alternatives.
- **The digests are kept per repository, not per upstream,** unlike cached
  content: a changed login or URL must not lose them, as in
  [ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename).
- **Without a digest from an index, the first use on record counts,** so a
  package that was checked once keeps its bytes also after the digests were
  emptied. It counts only then: beside a new index it would let old bytes pass.
- **A `.deb` with neither is served all the same,** under a key of its own that
  ends in `/unverified`. It is `UNVERIFIED`, counts as content that can change,
  with the repository's `ttl` and `maxStale`, and claims no first use.
- **What Nucleus would learn nothing from is a 404:** index patches (such as
  `Packages.diff/`), and a `Packages` in another compression than GZIP or XZ.
  apt then takes the full index, or the next compression. It prefers bzip2 to
  GZIP where both are listed, as docker.com does. Asked for by its hash, a
  `Packages` in bzip2 is downloaded and stored before the 404, since only its
  content tells what it is.
- **A `.deb` is cached under** `<package>/<version>/-/<its whole path>`, both
  taken from its file name, so that one deny rule covers it in every suite.
- **At most `limits.lookUps` `Packages` are parsed at once, by default half as
  many as there are processors, and at least one,** together with the look-ups
  of
  [ADR-36](#adr-36-p2-repositories-with-documents-packed-anew-and-checksums-from-the-stored-one)
  and of
  [ADR-34](#adr-34-pypi-indexes-asked-for-json-alone-with-pages-that-nucleus-writes).
  Each is also recorded in its place, so that clients that ask for a new one at
  the same time do not all parse it. The last 4096 of each repository that were
  refused are remembered until a restart. So a place is also held while the
  database works, and the look-ups of p2 and PyPI wait meanwhile. With a silent
  database, looking an index up took 15 to 20 seconds. Recording one has a limit
  that is 50 seconds longer, so up to 70.

Rejected:

- **Looking each `.deb` up in the indexes, as for p2.** The operator would have
  to list every index, and a forgotten suite would be a 404. The largest index
  measured has 64,755 packages and takes about a second as XZ, for each package
  that is not stored.
- **Passing every `.deb` on without a digest.** A bad first download would reach
  every client until it is evicted, and `deniedDigests` could act only at the
  end of a download.
- **A 404 for a `.deb` without a recorded digest.** With an emptied database,
  clients that have current lists would get no package until the suite changes,
  which can take months, and `apt-get update` would not help.
- **Checking the signature of `InRelease` in Nucleus.** It needs a library for
  OpenPGP, keys in the configuration, and an outage at each change of a key that
  the operator misses. A replayed old file would still pass.
- **Replacing a recorded digest by a later one.** A forged index could displace
  the right digest for good, since the genuine index is recorded already.
- **`Release` with `Release.gpg`**
  ([#166](https://github.com/Carpenter-Softworks/Nucleus/issues/166)), for now.
  Of the archives looked at, Jenkins alone needs it, and the pair can disagree.
- **Source packages and the installer's files**
  ([#129](https://github.com/Carpenter-Softworks/Nucleus/issues/129)), for now:
  their checksums stand in lists of another form. **Index patches**
  ([#130](https://github.com/Carpenter-Softworks/Nucleus/issues/130)), for now.
- **Reading an index inside the fill,** before it is stored. Each request for a
  refused one would download it again.
- **A limit on the recorded digests.** It takes an archive that the operator
  configured to fill the database, and past a limit packages would go unchecked.
- **A `Last-Modified`**
  ([ADR-20](#adr-20-ranges-and-conditions-only-for-verified-content)). apt sends
  no `If-None-Match`, so it downloads each `InRelease` again: 231 KB for
  Debian's three suites.

Consequences: a stored `.deb` is not always a checked one: the web UI and
`cache_entry` show which. A wrong one is served until its `ttl` is over, and
while the upstream does not answer for `maxStale` more, and apt refuses it. A
forged `InRelease` from a hostile or later mirror is refused by apt and not by
Nucleus. Until the next refresh, updates fail. A forged index can also add a
digest, and a wrong `.deb` that fits it can claim the first use: the right file
is then refused until the operator accepts it
([ADR-17](#adr-17-trust-on-first-use-history-keyed-without-the-upstream-and-claimed-before-the-rename)).
A client with `[trusted=yes]` checks nothing.

The XZ library is under 0BSD, which devkit's list of licenses lacks, so the poms
add it until that list has it. It is one more jar in the closure
([ADR-14](#adr-14-dependency-closure-verified-by-checksum-in-ci-and-release-builds)).
The digests are never deleted, and the store's quota does not count them. An
index of 64,755 packages takes 32 MB and about a second to record; one with as
many as the reader takes, 250,000, about four times that. The two tables can be
emptied together, and packages without a first use are then unchecked until
their index passes again. What a forged index added outlives the mirror that
sent it, until the operator deletes it ([operations](operations.md)). After a
move to an archive with other files under the same names, those are refused
until its indexes have passed, and a package that Nucleus had before until the
operator accepts it. The first client of a new `Packages` waits until Nucleus
has all of it. A hostile one of 256 MiB, packed as XZ in tiny pieces, holds its
place for over a minute, once. `Valid-Until` is not looked at: a stored
`InRelease` that is past it makes apt fail, which is the purpose of that field.
Without `by-hash`, an index that nobody fetched yet can fail for a `ttl` after
the upstream moved on. In a flat repository whose source line names a directory
(`deb URL dir/`), the packages are never matched with their digests, since they
lie relative to the URL and Nucleus cannot see where that ends. A client with a
list of mirrors that names the archive after Nucleus gets what is a 404 here
from the archive, so Nucleus learns nothing, unless the client's settings
exclude index patches and bzip2, as [operations](operations.md) tells operators.

**Premise:** apt asks for the full `Packages` when an index patch or a
compression is a 404, and checks each file itself.
**Guard:** watcher: `AptIT` for the first half, with index patches and with
bzip2, and for the signature of an `InRelease`, which apt checks. That apt
refuses a package with other bytes than its list names was seen by hand with apt
3.0.4 on 2026-12-28, and on 2026-12-31 with 2.6.2, 2.8.4, 3.0.4, 3.2.1 and
3.3.9, which also installed a package through Nucleus: repeat that before a new
major version of apt is supported. It matters for a package under `/unverified`,
which Nucleus serves unchecked.

## ADR-39: Releases from a signed tag, with an image for two platforms

**Status:** Accepted
**Date:** 2026-12-29 (tried by hand without a tag: 2027-01-01)

Context: whoever wanted to run Nucleus had to build it from a checkout. A
deployment that pins images by digest, and gets its updates as pull requests,
could not use it.

Decision: a signed tag `X.Y.Z`, which `make tag` makes, starts
`.github/workflows/release.yml`; `X.Y.ZrcN` and `X.Y.Z-rcN` make a prerelease.
It refuses a tag that GitHub does not verify, or whose commit is not on `main`
with a green `gates` check. It builds the application once, from listed
artifacts only
([ADR-14](#adr-14-dependency-closure-verified-by-checksum-in-ci-and-release-builds)),
and on x86-64 and arm64 it runs the end-to-end tests on that build and checks an
image from the same files behind its proxy. Then it builds the image for both
platforms and pushes it to `ghcr.io/carpenter-softworks/nucleus`, tagged with
the version and not with `latest`, attests where it was built, and drafts a
release that names the digest. The operator reads the draft and publishes it.
Only the job that pushes may write, and it runs neither Maven nor code of the
project.

For the tests, Maven checks against devkit's list alone, which lacks some of
their dependencies, and every job of a run can replace the files that jobs hand
on. So the tests run in jobs of their own, and the job that pushes goes by the
checksum that the building job gave before.

Neither the push to GitHub's registry nor the attestation needs a secret: the
run's own token pushes, and its identity signs. The attestation ties a digest to
this workflow and its tag, which the registry's tag alone does not.

The version comes from the tag; the poms keep a placeholder. Maven checks the
project's own modules too once their version is no snapshot, and no list can
have them. So `scripts/closure.sh` builds twice: first the placeholder, where
every artifact has to be listed, then the version, offline, where nothing new
can come in and a wrong checksum still fails.

`deploy/` still builds from a checkout, and an operator names the image of a
release in `compose.override.yaml`. Only the latest release gets security fixes.

One build serves both platforms, since Java's bytecode does. Its only native
library, that of `brotli4j` for x86-64, is loaded for HTTP compression alone,
which is off, as is Quarkus's default. So arm64 costs little more than a second
run of the tests.

Rejected:

- **The published image as the default of `deploy/compose.yaml`.** Its digest is
  known only after the release, so each one would need a second pull request.
- **Trusting the green check alone.** It tested an earlier build of the commit,
  not the files that ship.
- **Publishing the release from the workflow.** Nobody would read what it says
  before others act on it.
- **A `latest` tag.** It would move under a deployment that names it.
- **An emulator for arm64.** None is needed: the Dockerfile runs commands only
  on the platform that builds.

Consequences: a fault in the workflow shows only once a tag is pushed, since
nothing else starts it. The image can be pulled by its version as soon as it is
pushed, before the operator reads the draft: the release announces it and does
not hold it back. If a run fails after the push, the image is in the registry
without a release, and a new run of the workflow replaces it. Once there is a
draft, a new run is refused until the operator deletes it. The images that ship
are not themselves started before, only one from the same files. GitHub's
documentation says both that a workflow's new package is as public as the
repository and that it is private, so the first release shows whether the
operator has to publish the package, once. The checks of the tag catch mistakes.
They do not stop somebody with write access to the repository, who can push a
tag with another workflow: whoever may push may publish. HTTP compression would
need `brotli4j`'s library for arm64 in the build first.

Tried by hand on 2027-01-01, on x86-64 and with a registry on the same machine:
the build of a version 0.1.0 from listed artifacts, the image for both platforms
with the workflow's BuildKit and no emulator, and a start of the x86-64 image
named by its digest. No tag exists yet, so the workflow has never run. What only
the first one can show is listed in
[#167](https://github.com/Carpenter-Softworks/Nucleus/issues/167): the run
itself, arm64, GitHub's registry, the attestation and the draft.
