# nucleus

nucleus is a self-hosted pull-through cache for Maven, PyPI, npm, OCI/Docker
images, NVD data feeds and Eclipse p2 repositories. It is built for operators
who want one trustworthy cache in front of their build network, without the
usage caps of a vendor's free tier.

Pull-through only: everything nucleus caches can be fetched again from its
upstream, and hosting your own packages is out of scope
([ADR-5](docs/decisions.md#adr-5-pull-through-only)).

## Status

Pre-alpha. nucleus serves release artifacts, checksum files and signatures of
Maven repositories, and NVD's yearly and modified data feeds with their `.meta`
files. It does not serve `maven-metadata.xml` or snapshots yet, so a build has
to fix every version, those of its plugins included, and a plugin that the POM
does not name needs its full name and version on the command line. npm, PyPI,
OCI and p2 repositories can be configured but are not served yet.

To use it, name the repository's `publicUrl` as a mirror in Maven's
`settings.xml`:

```xml
<mirror>
  <id>nucleus</id>
  <mirrorOf>central</mirrorOf>
  <url>https://maven.example.org/</url>
</mirror>
```

With `*` instead of `central`, Maven would also ask Maven Central, through
nucleus, for your private artifacts by name.

For NVD's data feeds, give dependency-check the repository's `publicUrl` with
the pattern of the file names, as `nvdDatafeedUrl`; with the directory alone it
asks for names that NVD does not have:

```text
https://nvd.example.org/nvdcve-2.0-{0}.json.gz
```

nucleus fetches the feeds without an API key.

Every repository states in `access` who may read it. If it needs a token,
[operations](docs/operations.md#tokens-for-clients) says how to make one and
where Maven takes it from.

## Building

```sh
make help    # every target
make check   # verify the toolchain
make lint    # repository gates, then the Java quality gates
make test    # tests, 100% line and branch coverage, the Java quality gates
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
fetch and verify the pinned tools. See `.devkit/README.md` (after the first
`make` run) for the full list.

## Documentation

- [docs/decisions.md](docs/decisions.md) records the design decisions and the
  reasoning behind them.
- [docs/deployment.md](docs/deployment.md) sets up nucleus on one machine. No
  image is published; [deploy/](deploy/) builds one.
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
