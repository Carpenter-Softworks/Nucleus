#!/usr/bin/env bash
# Downloads the JDK that the workflows install to $RUNNER_TEMP/jdk.tar.gz and verifies it.
# Pinned because setup-java's own temurin asks Adoptium's API for the newest 25, and
# Adoptium took that API offline on 2026-12-24 to investigate a security incident. When that began
# is not known. The checksum for x64 is unchanged since 2026-11-20, when Adoptium's container
# Dockerfiles first named it. Both files passed the check below on 2027-01-01, when Adoptium's issue on
# the incident said nothing of the key.
# Renovate proposes a newer build only for the images that AGENTS.md names under "Deployment".
# ImagesTest then fails until this file names the same build: check the signatures of the new
# files, then change the URL, the checksums and what is said of them here.
#
# To check one, with the new file as jdk.tar.gz and the file at its URL plus ".sig" as jdk.sig:
#   export GNUPGHOME="$(mktemp -d)"
#   gpg --keyserver hkps://keyserver.ubuntu.com --recv-keys 3B04D753C9050D9A5D343F39843C48A565F8F04B
#   gpg --verify jdk.sig jdk.tar.gz &&
#     tar -xzOf jdk.tar.gz --wildcards '*/release' | cat -v && sha256sum jdk.tar.gz
# gpg has to say "Good signature", name that primary key, and say nothing against the key but that it is
# not certified: a revoked key gives a "Good signature" too. A signature does not cover the file's name,
# so what tar prints has to describe the build that the URL names, or another genuine one would pass: its
# IMPLEMENTOR_VERSION and OS_ARCH, with the IMAGE_TYPE "JDK" and the LIBC "gnu".
# The checksum to put here is the one that sha256sum printed.
# That the key is Adoptium's is known from its blog, which named it in 2022, archived at
# https://web.archive.org/web/20220808105107/https://blog.adoptium.net/2022/07/gpg-signed-releases/
# No signature shows whether somebody else holds the key too, and a key server can lack a revocation.
# Before trusting the key, whatever the date of the signature, read what Adoptium has said of it since
# the incident: https://github.com/adoptium/infrastructure/issues/4634
set -euo pipefail

case $(uname -m) in
  x86_64) arch=x64 sha256=760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0 ;;
  aarch64) arch=aarch64 sha256=c37879e0d08eeb1baa69fcbb7758cd455b7b1c0ceab1e2a136ccb1713c530984 ;;
  *) echo "no JDK is pinned for $(uname -m)" >&2; exit 1 ;;
esac
curl -fsSL --retry 3 --retry-all-errors --max-time 150 -o "$RUNNER_TEMP/jdk.tar.gz" \
  https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jdk_${arch}_linux_hotspot_25.0.5.1_2.tar.gz
echo "$sha256  $RUNNER_TEMP/jdk.tar.gz" | sha256sum -c -
