# Nucleus

Nucleus is a self-hosted pull-through cache for Maven, PyPI, npm, OCI/Docker
images, NVD data feeds, Eclipse p2 and apt repositories. It is built for
operators who want one trustworthy cache in front of their build network,
without the usage caps of a vendor's free tier.

Pull-through only: Nucleus caches what its upstreams offer, and hosting your own
packages is out of scope ([ADR-5](docs/decisions.md#adr-5-pull-through-only)).

## Status

Pre-alpha. Nucleus serves Maven repositories: release artifacts, snapshots,
`maven-metadata.xml`, checksum files and signatures. It serves the packages of
npm registries to npm and pnpm, without `npm audit`: name the repository's
`publicUrl` as `registry`, and see
[operations](docs/operations.md#npm-and-pnpm). It serves the projects of PyPI
indexes to pip and uv. It serves NVD's yearly and modified data feeds with their
`.meta` files, and Eclipse p2 repositories. It serves container images by tag
and digest to docker, containerd, podman and crane, and fetches the token that a
registry asks for. It serves the binary packages of apt repositories.

For Maven, name the repository's `publicUrl` as a mirror in `settings.xml`:

```xml
<mirror>
  <id>nucleus</id>
  <mirrorOf>central</mirrorOf>
  <url>https://maven.example.org/</url>
</mirror>
```

With `*` instead of `central`, Maven would also ask Maven Central, through
Nucleus, for your private artifacts by name.

A snapshot repository is a repository of its own in Nucleus, with its own
`publicUrl`. It takes a second `<mirror>`, whose `mirrorOf` is the id that the
POM gives that repository.

Nucleus asks the upstream for a `maven-metadata.xml` again once the repository's
`ttl` is over, which is 10 minutes by default. A new version or snapshot build
is seen only once it is over, also with `mvn -U`.

For pip and uv, the repository's `publicUrl` is the index. For pip, in
`pip.conf`:

```ini
[global]
index-url = https://pypi.example.org/simple/
```

For uv, in `pyproject.toml`:

```toml
[[tool.uv.index]]
url = "https://pypi.example.org/simple/"
default = true
```

Name no extra index beside it: with pip's `--extra-index-url`, names are looked
up in both indexes. [Operations](docs/operations.md#pip-and-uv) says what is not
served and where a token goes.

For NVD's data feeds, give dependency-check the repository's `publicUrl` with
the pattern of the file names, as `nvdDatafeedUrl`; with the directory alone it
asks for names that NVD does not have:

```text
https://nvd.example.org/nvdcve-2.0-{0}.json.gz
```

Nucleus fetches the feeds without an API key.

For Eclipse p2, one repository in Nucleus serves the update sites of a host. Put
its `publicUrl` in place of the host's address, such as
`https://p2.example.org/releases/2026-12` for
`https://download.eclipse.org/releases/2026-12`, and see
[operations](docs/operations.md#eclipse-p2).

For container images, put the host of the repository's `publicUrl`, and its path
if it has one, before the image's name at the registry:

```sh
docker pull oci.example.org/library/alpine:3
```

As a mirror that a client asks before the registry, Nucleus cannot keep an image
out: the client goes on to the registry after a refusal. See
[operations](docs/operations.md#keeping-a-denied-image-out).

For apt, one repository in Nucleus serves the archives of a host. Put its
`publicUrl` in place of the host's address and keep the archive's key. For
Debian, in `/etc/apt/sources.list.d/debian.sources`:

```text
Types: deb
URIs: https://apt.example.org/debian
Suites: trixie trixie-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp

Types: deb
URIs: https://apt.example.org/debian-security
Suites: trixie-security
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
```

[Operations](docs/operations.md#apt) says what is not served and what a client
needs besides.

A read-only web UI shows how the repositories are set up, how their upstreams
last answered and what is cached. It is off until you
[turn it on](docs/deployment.md#the-web-ui).

Every repository states in `access` who may read it. If it needs a token,
[operations](docs/operations.md#tokens-for-clients) says how to make one and
where Maven, npm, dependency-check, pip, uv, container clients and apt take it
from.

## Lock-in

Clients reach Nucleus through standard protocols and the mirror settings of
their own tools, so to leave, you set those back.
[Moving away from Nucleus](docs/operations.md#moving-away-from-nucleus) lists
the steps. Some things cost more than a setting: images that are named by
Nucleus's host change their names, and the lockfiles of npm and uv and the
addresses of p2 and apt repositories can name Nucleus in project files.

A cached copy can be the only one left, once the upstream has deleted or
replaced a file. Nucleus is no archive, and deletes files to make room for
others. So [back up](docs/operations.md#backup) the configuration and the
database: only that holds the digest that each artifact had first. Back up the
store as well if you could not do without such a file.

Nucleus has no telemetry, no license checks and no feature tiers.

## Building

```sh
make help    # every target
make check   # verify the toolchain
make lint    # repository gates, then the Java quality gates
make test    # tests, 100% line and branch coverage, the Java quality gates
make e2e     # end-to-end tests with real clients, in containers
make closure # build from artifacts with a listed checksum only, as CI does
```

On a fresh clone, run any `make` target (for example `make check`) once before
importing the project into an IDE: devkit's parent POM resolves from `.devkit`,
which `devkitw` creates. A "Non-resolvable parent POM" error means it has not
run. Run `make hooks` once per clone and after each devkit bump.

The gates come from devkit, pinned in `devkit.toml`. You need JDK 25, git 2.36
or later, GNU make, `ssh-keygen` (OpenSSH 8.1 or later), bash, python3 3.11 or
later, and node 22.22.2 or later with npm (the Markdown gate). `make test` needs
a running Docker daemon: `app`'s tests start PostgreSQL through Quarkus Dev
Services. The first run also needs curl, tar and `sha256sum` or `shasum`, to
fetch and verify the pinned tools. `make e2e` needs Docker Engine 28 or later
with Compose, and the internet to pull and build its images. See
`.devkit/README.md` (after the first `make` run) for the full list.

## Documentation

- [docs/decisions.md](docs/decisions.md) records the design decisions and the
  reasoning behind them.
- [docs/deployment.md](docs/deployment.md) sets up Nucleus on one machine,
  with the image of a release or one built from a checkout.
- [docs/nucleus.example.yaml](docs/nucleus.example.yaml) shows every
  configuration key and how to name the file.
- [docs/operations.md](docs/operations.md) holds the procedures for operators.
- Work is tracked in the
  [issue tracker](https://github.com/Carpenter-Softworks/Nucleus/issues).
- Report vulnerabilities as [SECURITY.md](SECURITY.md) describes.

## License

Copyright Carpenter Softworks. Licensed under the GNU Affero General Public
License, version 3 or (at your option) any later version
(AGPL-3.0-or-later). The full text is in [LICENSE](LICENSE).
