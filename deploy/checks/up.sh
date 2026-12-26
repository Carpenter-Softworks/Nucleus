#!/usr/bin/env bash
# Starts the baseline stack and Upstream.java as compose project nucleus-check, for checks.sh.
# Usage, after "make install": deploy/checks/up.sh <baseline|encode>
# baseline: the tracked Caddyfile. encode: the same plus "encode gzip zstd", which the checks must fail.
# Everything generated goes under work/. down.sh removes the stack.
# Upstream.java runs in a container, since a host firewall can drop what a container sends to a port
# of the host itself.
set -euo pipefail
mode=${1:-}
[[ $mode == baseline || $mode == encode ]] || { echo "usage: $0 <baseline|encode>" >&2; exit 2; }
R=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$R/../.." && pwd)
W=$R/work
C=$W/certs
D=$W/root/deploy
# The shell's variables would override deploy/.env.
unset PROXY_HOSTS PROXY_TLS PROXY_ADDRESS QUARKUS_DATASOURCE_PASSWORD COMPOSE_FILE COMPOSE_PROJECT_NAME

run() { printf '+' >&2; printf ' %q' "$@" >&2; echo >&2; "$@"; }
dc() { run docker compose -p nucleus-check "$@"; }

app=$repo/app/target/quarkus-app
[[ -f $app/quarkus-run.jar ]] || { echo "no $app/quarkus-run.jar: run make install first" >&2; exit 1; }

# A throwaway CA and a server certificate for upstream.test, valid for 30 days.
if [[ ! -s $C/ca.crt || ! -s $C/upstream.crt || ! -s $C/upstream.key ]]; then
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
  run chmod 644 "$C/ca.crt" "$C/upstream.crt"
fi
# Fails for an expired certificate too: then remove work/certs.
run openssl verify -CAfile "$C/ca.crt" -verify_hostname upstream.test "$C/upstream.crt"

run rm -rf "$W/classes"
run javac --release 25 -Xlint:all -Werror -d "$W/classes" "$R/Upstream.java"

# certs/ exists here, or Docker would create it as root for the proxy's mount.
run mkdir -p "$D/certs"
for f in compose.yaml Caddyfile Dockerfile; do
  run cp "$repo/deploy/$f" "$D/$f"
done
run cmp "$repo/deploy/compose.yaml" "$D/compose.yaml"
run cmp "$repo/deploy/Dockerfile" "$D/Dockerfile"
if [[ $mode == baseline ]]; then
  run cmp "$repo/deploy/Caddyfile" "$D/Caddyfile"
else
  awk '/^\treverse_proxy / { print "\tencode gzip zstd"; n++ } { print } END { exit n != 1 }' \
    "$repo/deploy/Caddyfile" >"$D/Caddyfile"
  echo "+ diff $repo/deploy/Caddyfile $D/Caddyfile"
  diff "$repo/deploy/Caddyfile" "$D/Caddyfile" || [[ $? == 1 ]]
  changed=$(diff "$repo/deploy/Caddyfile" "$D/Caddyfile" | grep -c '^[<>]') || true
  [[ $changed == 1 ]]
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

if [[ ! -e $D/.env ]]; then
  echo "+ write $D/.env (mode 600, the password is not printed)"
  password=$(openssl rand -hex 32)
  (umask 077 && printf 'QUARKUS_DATASOURCE_PASSWORD=%s\nPROXY_HOSTS=maven.check.test\nPROXY_ADDRESS=127.0.0.1\n' \
    "$password" >"$D/.env")
fi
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
      /checks/certs/upstream.crt, /checks/certs/upstream.key, /checks/upstream.log]
    # work/: the classes, the certificate and the request log.
    volumes:
      - ../..:/checks
    networks:
      upstreamnet:
        aliases: [upstream.test]
    read_only: true
    cap_drop: [ALL]
    security_opt: [no-new-privileges:true]
networks:
  upstreamnet:
    internal: true
EOF
run cp "$C/ca.crt" "$D/upstream-ca.crt"
run chmod 644 "$D/upstream-ca.crt"

cd "$D"
running=$(docker compose -p nucleus-check ps --status running --services | sort | tr '\n' ' ')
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
# Also when the stack runs already: a new build of the application gets a new container.
dc up -d --build --wait
# Compose does not restart a container for a file that changed: the classes and the Caddyfile.
[[ $running != "nucleus postgres proxy upstream " ]] || dc restart upstream proxy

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
  code=$(curl -s -m 5 -o /dev/null -w '%{http_code}' --cacert "$W/caddy-root.crt" \
    --resolve maven.check.test:443:127.0.0.1 https://maven.check.test/) && break
  sleep 1
done
echo "GET https://maven.check.test/ answers $code"
[[ $code != 000 ]]
echo "+ the running proxy's Caddyfile is the one in $D"
docker compose -p nucleus-check exec -T proxy cat /etc/caddy/Caddyfile | cmp - "$D/Caddyfile"
dc ps
echo "upstream.test inside the nucleus container:"
dc exec -T nucleus getent hosts upstream.test
