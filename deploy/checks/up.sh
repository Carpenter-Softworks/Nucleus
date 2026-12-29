#!/usr/bin/env bash
# Starts the baseline stack and Upstream.java as compose project nucleus-check, for checks.sh.
# Usage, after "make closure": deploy/checks/up.sh <baseline|encode>
# baseline: the tracked Caddyfile. encode: the same plus "encode gzip zstd", with which the checks wrong
# and short have to fail.
# Every file it makes goes under work/, and compose builds two images. down.sh removes the stack and
# those images.
# One checkout at a time: the project's name is fixed, so a start removes the stack of any other.
# Upstream.java runs in a container, since a host firewall can drop what a container sends to a port
# of the host itself.
set -euo pipefail
mode=${1:-}
[[ $mode == baseline || $mode == encode ]] || { echo "usage: $0 <baseline|encode>" >&2; exit 2; }
# The shell's variables would override deploy/.env, or change what cd prints.
unset PROXY_HOSTS PROXY_TLS PROXY_ADDRESS QUARKUS_DATASOURCE_PASSWORD CDPATH \
  COMPOSE_FILE COMPOSE_PROJECT_NAME COMPOSE_ENV_FILES COMPOSE_DISABLE_ENV_FILE
# R: this directory. W: all that is generated. C: the certificates. D: the copy of deploy/ that compose
# works in.
R=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$R/../.." && pwd)
W=$R/work
C=$W/certs
D=$W/root/deploy

run() { printf '+' >&2; printf ' %q' "$@" >&2; echo >&2; "$@"; }
dc() { run docker compose -p nucleus-check "$@"; }

app=$repo/app/target/quarkus-app
[[ -f $app/quarkus-run.jar ]] || { echo "no $app/quarkus-run.jar: run make closure first" >&2; exit 1; }
# Always from nothing: no container, volume or file of an earlier run decides what is measured.
run "$R/down.sh"
# Before the first file is read: checks.sh takes a file that is newer than this one for changed since.
run mkdir -p "$W"
: >"$W/started"

# A throwaway CA and a server certificate for upstream.test, new at every run. The CA's key is not kept.
run rm -rf "$C"
run mkdir -p "$C"
(
  umask 077
  run openssl req -x509 -newkey rsa:2048 -noenc -days 30 -subj '/CN=nucleus-check throwaway CA' \
    -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
    -keyout "$C/ca.key" -out "$C/ca.crt"
  run openssl req -x509 -newkey rsa:2048 -noenc -days 30 -subj '/CN=upstream.test' \
    -CA "$C/ca.crt" -CAkey "$C/ca.key" -addext 'subjectAltName=DNS:upstream.test' \
    -addext 'basicConstraints=critical,CA:FALSE' \
    -addext 'keyUsage=critical,digitalSignature,keyEncipherment' \
    -addext 'extendedKeyUsage=serverAuth' -keyout "$C/upstream.key" -out "$C/upstream.crt"
)
run rm "$C/ca.key"
run chmod 644 "$C/ca.crt" "$C/upstream.crt"
run openssl verify -CAfile "$C/ca.crt" -verify_hostname upstream.test "$C/upstream.crt"

run rm -rf "$W/classes"
run javac --release 25 -Xlint:all -Werror -d "$W/classes" "$R/Upstream.java"

# certs/ exists here, or Docker would create it as root for the proxy's mount.
run mkdir -p "$D/certs"
run cp "$repo/LICENSE" "$W/root/"
for f in compose.yaml Caddyfile Dockerfile; do
  run cp "$repo/deploy/$f" "$D/$f"
done
if [[ $mode == encode ]]; then
  awk '/^\treverse_proxy / { print "\tencode gzip zstd"; n++ } { print } END { exit n != 1 }' \
    "$repo/deploy/Caddyfile" >"$D/Caddyfile" ||
    { echo "deploy/Caddyfile has not exactly one line that is a tab and reverse_proxy" >&2; exit 1; }
  echo "+ diff $repo/deploy/Caddyfile $D/Caddyfile"
  diff "$repo/deploy/Caddyfile" "$D/Caddyfile" || [[ $? == 1 ]]
fi
run chmod 644 "$D/Caddyfile"
caddy=$(sed -n 's/^ *image: \(caddy:[^ ]*\)$/\1/p' "$D/compose.yaml")
[[ -n $caddy ]] || { echo "no caddy image in compose.yaml" >&2; exit 1; }
run docker run --rm -e PROXY_HOSTS=maven.check.test -e PROXY_TLS=internal \
  -v "$D/Caddyfile:/etc/caddy/Caddyfile:ro" "$caddy" \
  caddy validate --adapter caddyfile --config /etc/caddy/Caddyfile

run rm -rf "$W/root/app/target/quarkus-app"
run mkdir -p "$W/root/app/target"
run cp -a "$app" "$W/root/app/target/quarkus-app"

echo "+ write $D/.env (mode 600, the password is not printed)"
password=$(openssl rand -hex 32)
(umask 077 && printf 'QUARKUS_DATASOURCE_PASSWORD=%s\nPROXY_HOSTS=maven.check.test\nPROXY_ADDRESS=127.0.0.1\n' \
  "$password" >"$D/.env")
echo "+ write $D/compose.override.yaml"
cat >"$D/compose.override.yaml" <<EOF
services:
  nucleus:
    networks: [upstreamnet]
    volumes:
      - type: bind
        source: ./upstream-ca.crt
        target: /etc/nucleus/upstream-ca.crt
        read_only: true
        bind:
          create_host_path: false
  upstream:
    build:
      context: ..
      dockerfile: deploy/Dockerfile
    # The host's user, so that upstream.log belongs to it.
    user: "$(id -u):$(id -g)"
    entrypoint: [java, -cp, /checks/classes, Upstream, "8443",
      /checks/upstream.crt, /checks/upstream.key, /checks/upstream.log]
    # Of work/ only what it needs, and it can write only its request log.
    volumes:
      - ../../classes:/checks/classes:ro
      - ../../certs/upstream.crt:/checks/upstream.crt:ro
      - ../../certs/upstream.key:/checks/upstream.key:ro
      - ../../upstream.log:/checks/upstream.log
    networks:
      upstreamnet:
        aliases: [upstream.test]
    read_only: true
    cap_drop: [ALL]
    security_opt: [no-new-privileges:true]
    logging:
      driver: local
# Like the internal networks of the baseline: the host has no address in it.
networks:
  upstreamnet:
    internal: true
    driver_opts:
      com.docker.network.bridge.gateway_mode_ipv4: isolated
EOF
# The request log exists before the first start, or Docker makes a directory of that name.
: >>"$W/upstream.log"
run cp "$C/ca.crt" "$D/upstream-ca.crt"
run chmod 644 "$D/upstream-ca.crt"

cd "$D"
# First, since nucleus.yaml names the subnet that Docker gives the network of the upstream.
dc up -d --build upstream
subnet=$(docker network inspect -f '{{range .IPAM.Config}}{{println .Subnet}}{{end}}' nucleus-check_upstreamnet)
[[ $subnet =~ ^[0-9.]+/[0-9]+$ ]] || { echo "not one IPv4 subnet for upstreamnet: $subnet" >&2; exit 1; }
echo "+ write $D/nucleus.yaml (upstreamnet is $subnet)"
cat >"$D/nucleus.yaml" <<EOF
store:
  directory: /var/lib/nucleus
  quota: 2 GiB
repositories:
  maven:
    format: maven
    publicUrl: https://maven.check.test/
    access: [anonymous]
    upstreams:
      - url: https://upstream.test:8443/repo/
        privateAddresses:
          - $subnet
        caFile: /etc/nucleus/upstream-ca.crt
EOF
run chmod 644 "$D/nucleus.yaml"
dc up -d --build --wait --wait-timeout 300

for _ in {1..50}; do
  docker compose -p nucleus-check logs upstream >"$W/upstream.out" 2>&1
  grep -q 'listening on' "$W/upstream.out" && break
  sleep 0.2
done
grep 'listening on' "$W/upstream.out" || { echo "upstream did not start:" >&2; cat "$W/upstream.out" >&2; exit 1; }
dc exec -T upstream java -version

rm -f "$W/caddy-root.crt"
for _ in {1..30}; do
  dc cp proxy:/data/caddy/pki/authorities/local/root.crt "$W/caddy-root.crt" && break
  sleep 1
done
# The proxy has no health check: wait until it answers over TLS.
code=000
for _ in {1..60}; do
  code=$(curl -q --noproxy '*' -s -m 5 -o /dev/null -w '%{http_code}' --cacert "$W/caddy-root.crt" \
    --resolve maven.check.test:443:127.0.0.1 https://maven.check.test/) && break
  sleep 1
done
echo "GET https://maven.check.test/ answers $code"
[[ $code != 000 ]]
dc ps
echo "upstream.test inside the nucleus container:"
dc exec -T nucleus getent hosts upstream.test
# Last: checks.sh asks for it, and so never measures a stack that this script did not finish.
echo "$mode" >"$W/mode"
