#!/usr/bin/env bash
# Checks what the baseline's TLS proxy does with content. Takes about 5 minutes and prints everything.
# Usage, after up.sh with the same argument: deploy/checks/checks.sh <baseline|encode>
# Checks: start (healthy, serves), wrong and short (a bad download never looks whole), cache (the proxy
# keeps nothing), range (ranges while content arrives), silence (nothing arrives for long), busy
# (nucleus's 503 arrives). Saved bodies and headers: work/runs/<mode>/.
# Exits 0 if all pass, 1 if any check fails, 2 if the stack is not the one that up.sh made for this
# mode, or if a file that it was made from changed since. In mode encode, 1 is the good result if the
# FAIL lines are those of wrong and short alone and name only ".pom --http1.0 --compressed": read them.
# No set -e: a FAIL never ends the run.
set -uo pipefail
mode=${1:-}
[[ $mode == baseline || $mode == encode ]] || { echo "usage: $0 <baseline|encode>" >&2; exit 2; }
unset CDPATH COMPOSE_FILE COMPOSE_PROJECT_NAME COMPOSE_ENV_FILES COMPOSE_DISABLE_ENV_FILE
# R: this directory. W: all that up.sh generated. D: the copy of deploy/ that compose works in.
R=$(cd "$(dirname "$0")" && pwd)
W=$R/work
D=$W/root/deploy
TAG=r$(date +%s)
OUT=$W/runs/$mode
BASE=https://maven.check.test
MIB=1048576
declare -A PID
bad=()
TABLE=()
failed=0

dc() { (cd "$D" && docker compose -p nucleus-check "$@"); }

# up.sh writes the mode as its last step, and down.sh removes it.
[[ -f $W/mode && $(<"$W/mode") == "$mode" ]] ||
  { echo "the stack is not the one for $mode: run up.sh $mode" >&2; exit 2; }
# The stack is of the files as up.sh found them: none of them is newer than its start.
for f in deploy/compose.yaml deploy/Dockerfile deploy/Caddyfile deploy/checks/Upstream.java \
  LICENSE app/target/quarkus-app/quarkus-run.jar; do
  [[ ! $R/../../$f -nt $W/started ]] || { echo "$f changed since up.sh: run up.sh $mode" >&2; exit 2; }
done
# Only now: a call that cannot measure leaves the last run as it was.
rm -rf "$OUT"
mkdir -p "$OUT" || exit 2

# start <id> <curl arguments>: prints the command and runs it in the background.
start() {
  local id=$1
  shift
  rm -f "$OUT/$id".{body,hdr,w}
  # -q and --noproxy: neither a .curlrc nor a proxy variable of the caller applies.
  local cmd=(curl -q --noproxy '*' -s --cacert "$W/caddy-root.crt" --resolve maven.check.test:443:127.0.0.1
    -o "$OUT/$id.body" -D "$OUT/$id.hdr"
    -w '%{http_version}\n%{http_code}\n%{size_download}\n%{time_starttransfer}\n%{time_total}\n%{errormsg}\n' "$@")
  printf '[%s]$' "$id"
  printf ' %q' "${cmd[@]}"
  echo
  "${cmd[@]}" >"$OUT/$id.w" &
  PID[$id]=$!
}

# finish <id>: waits for it and sets RC HV CODE SIZE TTFB TT ERR BYTES BODY HDRS.
finish() {
  local v
  wait "${PID[$1]}"
  RC=$?
  mapfile -t v <"$OUT/$1.w"
  HV=${v[0]-} CODE=${v[1]-} SIZE=${v[2]-} TTFB=${v[3]-} TT=${v[4]-} ERR=${v[5]-}
  BODY=$OUT/$1.body HDRS=$OUT/$1.hdr
  BYTES=$(stat -c %s "$BODY" 2>/dev/null || echo 0)
  echo "[$1] exit=$RC http_version=$HV http_code=$CODE size_download=$SIZE time_starttransfer=$TTFB" \
    "time_total=$TT bytes_saved=$BYTES errormsg=$ERR"
}

req() { start "$@"; finish "$1"; }
running() { kill -0 "${PID[$1]}" 2>/dev/null && echo yes || echo no; }
path() { echo "/check/$1/1/$1-1.$2"; }
header() { tr -d '\r' <"$HDRS" 2>/dev/null | grep -i "^$1:" | sed 's/^[^:]*: *//' | paste -sd, -; }
headers() {
  local h v
  for h in "$@"; do
    v=$(header "$h")
    echo "    $h: ${v:-(absent)}"
  done
}
all_headers() { tr -d '\r' <"$HDRS" | sed '/^$/d; s/^/    /'; }
nlog() { dc logs --no-log-prefix nucleus 2>&1; }
access() { nlog | grep -F -- " $1 HTTP/"; }
access_count() { access "$1" | wc -l; }
# Looks up to 20 times, half a second apart, whether the access log has at least $2 lines for path $1.
await_access() { for _ in {1..20}; do (($(access_count "$1") >= $2)) && return; sleep 0.5; done; }
ulines() { grep -F -- " $1 /repo$2 " "$W/upstream.log"; }

eq() { [[ $2 == "$3" ]] || bad+=("expected $1 $2, saw ${3:-(nothing)}"); }
has() { [[ $3 == *"$2"* ]] || bad+=("expected $1 containing $2, saw ${3:-(absent)}"); }
verdict() {
  local line
  if ((${#bad[@]} == 0)); then
    line="PASS $1: $2"
  else
    line="FAIL $1: $(printf '%s | ' "${bad[@]}")"
    line=${line% | }
    failed=1
  fi
  echo "$line"
  TABLE+=("$line")
  bad=()
}

# matrix <kind> <runs>, for the check of that name. Every run has to be a cut-off or a refusal. A
# cut-off is a 200 that curl ends with its error 18 (closed before the declared length), 56 (the
# connection broke) or 92 (a stream error of HTTP/2). A refusal is a 502 without content: nucleus sends
# it when the download failed before it had sent anything, and the proxy when nucleus gives no answer.
# Every combination needs a cut-off, or it has measured nothing.
matrix() {
  local kind=$1 runs=$2 ver comp ext i flags key p what total=0
  for ver in --http2 --http1.1 --http1.0; do
    for comp in plain --compressed; do
      for ext in jar pom; do
        p=$(path "$kind-$TAG" "$ext")
        flags=("$ver")
        [[ $comp == plain ]] || flags+=("$comp")
        what=".$ext $ver $comp"
        local -A tally=()
        local cut=0 whole=0 other=0
        for ((i = 1; i <= runs; i++)); do
          req "$kind$ver-$comp-$ext-$i" -m 60 "${flags[@]}" "$BASE$p"
          echo "    fewer than $MIB bytes: $( ((BYTES < MIB)) && echo yes || echo "no ($BYTES)")"
          key="exit=$RC,http=$CODE,encoding=$(header content-encoding)"
          key+=",short=$( ((BYTES < MIB)) && echo yes || echo no)"
          tally[$key]=$((${tally[$key]:-0} + 1))
          if [[ $CODE == 200 && ($RC == 18 || $RC == 56 || $RC == 92) ]]; then
            cut=$((cut + 1))
          elif [[ $CODE == 200 && $RC == 0 ]]; then
            # The hazard: a 200 that the client takes for whole.
            whole=$((whole + 1))
          elif [[ $CODE != 502 || $BYTES != 0 ]]; then
            other=$((other + 1))
          fi
          total=$((total + 1))
        done
        echo "TALLY $kind $what:$(for key in "${!tally[@]}"; do printf ' [%s x%s]' "$key" "${tally[$key]}"; done)"
        ((whole == 0)) ||
          bad+=("expected a cut-off or a refusal in $runs/$runs of $what, saw a 200 with curl exit 0 in $whole")
        ((other == 0)) || bad+=("$other of $runs of $what were neither a cut-off nor a refusal")
        ((whole + other + cut > 0)) || bad+=("expected a cut-off in $what, saw only refusals")
      done
    done
  done
  verdict "$kind" "all $total runs were cut off or refused, with a cut-off in each of the 12 combinations"
}

echo "=== mode=$mode tag=$TAG output=$OUT ==="
curl --version | head -n 1

echo "=== start: sanity ==="
dc ps
health=$(dc ps --format '{{.Service}}={{.Health}}' | sort | tr '\n' ' ')
has "health of nucleus" "nucleus=healthy" "$health"
has "health of postgres" "postgres=healthy" "$health"
req start-root --http2 -m 30 "$BASE/"
eq "GET / http_version" 2 "$HV"
eq "GET / status" 404 "$CODE"
req start-host --http2 -m 30 -H 'Host: unknown.example.org' "$BASE/"
eq "unknown host status" 421 "$CODE"
for ext in jar pom; do
  p=$(path "good-$TAG" $ext)
  req start-good-$ext --http2 -m 60 "$BASE$p"
  eq ".$ext curl exit" 0 "$RC"
  eq ".$ext http_version" 2 "$HV"
  eq ".$ext status" 200 "$CODE"
  eq ".$ext bytes" $MIB "$BYTES"
  if [[ $ext == jar ]]; then all_headers; fi
  got=$(sha1sum <"$BODY" | cut -c1-40)
  req start-good-$ext-sha1 --http2 -m 60 "$BASE$p.sha1"
  want=$(tr -d '[:space:]' <"$BODY")
  echo "    sha1 of the file $got, served $p.sha1 $want"
  eq ".$ext SHA-1" "$want" "$got"
done
# What the proxy does tells the mode, not a file: it compresses in mode encode alone.
req start-encoding --http2 -m 60 --compressed "$BASE$(path "good-$TAG" pom)"
eq "a compressed .pom curl exit" 0 "$RC"
eq "a compressed .pom status" 200 "$CODE"
eq "a compressed .pom:" "$([[ $mode == encode ]] && echo yes || echo no)" \
  "$([[ -n $(header content-encoding) ]] && echo yes || echo no)"
verdict start "healthy, 404, 421, both good files whole with a matching SHA-1, compressed in encode alone"

echo "=== wrong: wrong content is cut off ==="
matrix wrong 10
echo "=== short: a broken-off upstream is cut off ==="
matrix short 5

echo "=== cache: the proxy keeps nothing ==="
p=$(path "good-$TAG" jar)
for i in 1 2 3; do
  req cache-good-$i -m 60 "$BASE$p"
  eq "request $i status" 200 "$CODE"
done
await_access "$p" 4
echo "    nucleus access log for $p:"
access "$p"
echo "    upstream.log for it:"
grep -F -- " /repo$p " "$W/upstream.log"
eq "access log lines (start's one and these three)" 4 "$(access_count "$p")"
eq "access log lines with 200" 4 "$(access "$p" | grep -c '" 200 ')"
eq "upstream GETs" 1 "$(ulines GET "$p" | wc -l)"
w=$(path "wrong-$TAG" jar)
before=$(access_count "$w")
req cache-wrong -m 60 "$BASE$w"
await_access "$w" $((before + 1))
after=$(access_count "$w")
echo "    access log lines for $w: $before before, $after after; the last one:"
access "$w" | tail -n 1
eq "new access log lines for the wrong file" 1 $((after - before))
verdict cache "every request reached nucleus, one upstream GET"

echo "=== range: ranges while content arrives ==="
RANGE_HEADERS=(cache-control content-length content-range etag accept-ranges content-encoding via)
for ext in jar pom; do
  id=range-$ext
  flags=()
  [[ $ext == jar ]] || flags=(--compressed)
  p=$(path "slow-$TAG" $ext)
  start $id-bg --http2 -m 150 "${flags[@]}" "$BASE$p"
  sleep 3
  echo "    background GET still running before (a): $(running $id-bg)"
  start $id-a -m 150 -r 0-1023 "${flags[@]}" "$BASE$p"
  sleep 1
  req $id-b -m 30 -I "${flags[@]}" "$BASE$p"
  still=$(running $id-bg)
  echo "    background GET still running after (b): $still"
  eq "the GET to be running during (a) and (b)" yes "$still"
  echo "  (b) HEAD while arriving:"
  headers "${RANGE_HEADERS[@]}"
  eq "(b) status" 200 "$CODE"
  has "(b) cache-control" no-store "$(header cache-control)"
  finish $id-a
  echo "  (a) range while arriving:"
  headers "${RANGE_HEADERS[@]}"
  eq "(a) curl exit" 0 "$RC"
  eq "(a) status" 200 "$CODE"
  eq "(a) bytes" $((8 * MIB)) "$BYTES"
  has "(a) cache-control" no-store "$(header cache-control)"
  finish $id-bg
  echo "  background GET:"
  headers "${RANGE_HEADERS[@]}"
  ((RC == 0 && BYTES == 8 * MIB)) || echo "    NOTE: the background GET did not end whole"
  req $id-c -m 60 -r 0-1023 "${flags[@]}" "$BASE$p"
  echo "  (c) range afterwards:"
  all_headers
  headers "${RANGE_HEADERS[@]}"
  eq "(c) curl exit" 0 "$RC"
  eq "(c) status" 206 "$CODE"
  eq "(c) bytes" 1024 "$BYTES"
  eq "(c) content-range" "bytes 0-1023/$((8 * MIB))" "$(header content-range)"
  await_access "$p" 4
  echo "    nucleus access log for $p:"
  access "$p"
  eq "access log lines (the GET, (a), (b) and (c))" 4 "$(access_count "$p")"
  eq "access log lines with 206" 1 "$(access "$p" | grep -c '" 206 ')"
  verdict $id "whole 200 and no-store while arriving, 206 afterwards, all four requests at nucleus"
done

echo "=== silence: a long silence ==="
p=$(path "nolength-$TAG" jar)
req silence --http2 -m 200 "$BASE$p"
all_headers
waited=$TTFB
eq "curl exit" 0 "$RC"
eq "http_version" 2 "$HV"
eq "status" 200 "$CODE"
awk -v t="$TTFB" 'BEGIN { exit !(t >= 60) }' || bad+=("expected time_starttransfer >= 60, saw $TTFB")
eq "bytes" $MIB "$BYTES"
[[ -n $(header content-length) ]] || bad+=("expected a content-length header, saw none")
got=$(sha1sum <"$BODY" | cut -c1-40)
req silence-sha1 --http2 -m 60 "$BASE$p.sha1"
want=$(tr -d '[:space:]' <"$BODY")
echo "    sha1 of the file $got, served $p.sha1 $want"
eq "SHA-1" "$want" "$got"
echo "    upstream.log:"
grep -F -- " /repo$p " "$W/upstream.log"
verdict silence "answered after $waited s, whole, with a length"

echo "=== busy: nucleus's 503 reaches the client ==="
# As many as one client gets while nothing else runs (downloads.perClientWhenIdle), then one more.
slow=(a b c d e f g h i j k l)
for k in "${slow[@]}"; do
  start "busy-$k" -m 150 "$BASE$(path "slow-$TAG$k" jar)"
done
sleep 2
p=$(path "slow-${TAG}m" jar)
req busy-m -m 60 "$BASE$p"
all_headers
echo "    body:"
if ((BYTES < 4096)); then sed 's/^/    /' "$BODY" 2>/dev/null; echo; else echo "    ($BYTES bytes, not printed)"; fi
icode=$CODE
eq "status" 503 "$CODE"
[[ -n $(header retry-after) ]] || bad+=("expected a retry-after header, saw none")
awk -v t="$TT" 'BEGIN { exit !(t >= 9 && t <= 20) }' || bad+=("expected time_total between 9 and 20, saw $TT")
await_access "$p" 1
echo "    nucleus access log for $p:"
access "$p"
(($(access "$p" | grep -c '" 503 ') >= 1)) || bad+=("expected a 503 line in nucleus's access log, saw none")
verdict busy "503 with Retry-After after $TT s"

echo "--- waiting for the slow downloads of this run to end ---"
for k in "${slow[@]}"; do finish "busy-$k"; done
[[ $icode == 503 ]] || slow+=(m)
pending=()
for _ in {1..120}; do
  pending=()
  for k in "${slow[@]}"; do
    ulines GET "$(path "slow-$TAG$k" jar)" >/dev/null || pending+=("$k")
  done
  ((${#pending[@]})) || break
  sleep 1
done
echo "    upstream.log, slow requests of this run:"
grep -F -- "/repo/check/slow-$TAG" "$W/upstream.log"
((${#pending[@]} == 0)) || echo "NOTE: after 120 s upstream.log has no GET for: ${pending[*]}"

echo "=== verdicts, mode=$mode tag=$TAG ==="
printf '%s\n' "${TABLE[@]}"
exit $failed
