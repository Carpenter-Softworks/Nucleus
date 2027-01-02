# Deployment

Nucleus, PostgreSQL and a TLS proxy run on one machine from
[deploy/compose.yaml](../deploy/compose.yaml). Its proxy, Caddy, is an example:
Nucleus works behind any TLS proxy that does what the top of
[nucleus.example.yaml](nucleus.example.yaml) lists. If you already run one, see
[A proxy of your own](#a-proxy-of-your-own).

Nucleus is pre-alpha and so far serves only Maven repositories, npm packages,
PyPI projects, NVD's data feeds, Eclipse p2 repositories, the packages of apt
repositories and [container images](operations.md#container-images) by tag and
digest ([Status](../README.md#status)). Each release has an image for
`linux/amd64` and `linux/arm64`; you can also build one from a checkout.

## Requirements

- Docker Engine 28.0 or later, which the isolated networks need, with Compose.
  Tried with 29.10.2 and 5.8.1.
- `openssl`.
- To check the image of a release, GitHub's `gh` 2.68.0 or later, logged in.
  Debian 13 has an older one.
- To build the image yourself, what [Building](../README.md#building) lists.

## Install

Check out the tag of the
[release](https://github.com/Carpenter-Softworks/Nucleus/releases) that you want
to run, or unpack its source archive: the files in `deploy/` belong to its
image. To build the image yourself instead, from any commit, run `make closure`
in the checkout. It checks every artifact from Maven Central against the
recorded checksums, which `make install` does only for a part of them.

Run every command from here on in `deploy/`, in bash: without `-f`, Compose
reads `compose.override.yaml` only there. Put your own changes into that file,
so that the tracked files stay as they are. Each key can be there only once, so
merge the examples of this page.

```sh
cd deploy
(umask 077 && set -C && printf 'QUARKUS_DATASOURCE_PASSWORD=%s\n' "$(openssl rand -hex 32)" >.env)
cp -n ../docs/nucleus.example.yaml nucleus.yaml
chmod 644 nucleus.yaml Caddyfile ui.caddy
```

This replaces no file that is there. The containers can read the files of the
last line only if everyone may. `nucleus.yaml` holds no secrets, unless you put
one into the URL of an upstream: of the tokens for clients, it has only the
hashes.

Add to `.env`:

- `PROXY_HOSTS`: the host of every `publicUrl`, separated by spaces. Caddy's own
  CA issues certificates for these names.
- The tokens for upstreams that `nucleus.yaml` names, such as
  `NPM_INTERNAL_TOKEN`. Compose reads `$` as a variable, so put a value that has
  one in single quotes. Keep the database password to letters and digits.
- `PROXY_ADDRESS`: this machine's IPv4 address in your own network. Without it,
  the proxy listens on every IPv4 address of the machine.

Keep the proxy off the internet: whoever reaches it can read every repository
whose `access` is `anonymous`. The others need a
[token](operations.md#tokens-for-clients). A port that Docker publishes bypasses
ufw.

Edit `nucleus.yaml`: its comments describe every key. Leave `store.directory` at
`/var/lib/nucleus`. A file that it names, such as a `caFile`, needs a mount in
`compose.override.yaml` like that of `nucleus.yaml` in `compose.yaml`, and user
10001 has to be able to read it.

To run the image of a release, take its digest from the page of the release and
check that the release workflow of this repository built it from that tag:

```sh
gh attestation verify "oci://ghcr.io/carpenter-softworks/nucleus@sha256:<digest>" \
  --repo Carpenter-Softworks/Nucleus --source-ref refs/tags/0.1.0 \
  --signer-workflow Carpenter-Softworks/Nucleus/.github/workflows/release.yml
```

This shows where the image comes from, not that anybody reviewed it. Name the
image in `compose.override.yaml`:

```yaml
services:
  nucleus:
    build: !reset null
    image: ghcr.io/carpenter-softworks/nucleus:0.1.0@sha256:<digest>
```

Then start:

```sh
docker compose up -d --wait
```

Without these lines, Compose uses the image that it built from the checkout.
Build it and start:

```sh
docker compose up -d --build --wait
```

`docker compose up` does not notice a later change to `nucleus.yaml` or to the
Caddyfile. Apply it with `docker compose restart nucleus proxy`, and a change to
`.env`, such as a new host in `PROXY_HOSTS` or a new token for an upstream, with
`docker compose up -d --wait`: a restart keeps the old values. A restart reports
no failed start, so run the [checks](#check-the-installation) after it.

### The database password

PostgreSQL takes the password from `.env` only when it creates its volume. To
change it later, set the new one in PostgreSQL, which asks for it twice, then
write it to `.env` and apply it:

```sh
docker compose exec postgres psql -X -U nucleus -c '\password' nucleus
docker compose up -d --wait
```

### Another disk for the store

The store is a Docker volume. To put it elsewhere, do this before the first
start. Create a directory on the mounted disk:

```sh
sudo install -d -m 700 -o 10001 -g 10001 /mnt/disk/nucleus
```

Name it in `compose.override.yaml`:

```yaml
services:
  nucleus:
    volumes:
      - type: bind
        source: /mnt/disk/nucleus
        target: /var/lib/nucleus
        bind:
          create_host_path: false
```

With `create_host_path: false` a missing directory is an error. Use a directory
below the mount point, so that it is missing when the disk is not mounted.

## Certificates

### Caddy's own CA

This is the default. Clients have to trust its root certificate. Copy it out:

```sh
docker compose cp proxy:/data/caddy/pki/authorities/local/root.crt ~/nucleus-ca.crt
```

Whoever has the CA's key, which is in the volume `proxy-data`, can pretend to be
any site to clients that trust it. So trust it per tool where the tool allows,
not for the whole system.

### Certificate files

Install the certificate, with its chain, and the key. They have to belong to
root: Caddy cannot read files of another user that only that user may read.

```sh
sudo install -d certs
sudo install -m 600 -o root -g root /path/to/tls.crt /path/to/tls.key certs/
```

In `.env`, set `PROXY_TLS=/certs/tls.crt /certs/tls.key` and leave `PROXY_HOSTS`
empty. Apply it with `docker compose up -d --wait`. After a renewal, run
`docker compose restart proxy`.

Caddy never asks a public CA itself. For a public name, an ACME client on the
host can write these files, with a DNS challenge.

## A proxy of your own

This example is for a Traefik that already runs in Docker on this machine and
has certificates that your clients trust. Tried with Traefik 3.8.3, with
certificates from files. Follow [Install](#install) without the `PROXY_`
settings, and before the start add this to `compose.override.yaml`:

```yaml
services:
  proxy: !reset null
  nucleus:
    labels:
      traefik.enable: "true"
      traefik.docker.network: nucleus_front
      # Keeps the route while Nucleus restarts.
      traefik.docker.allownonrunning: "true"
      traefik.http.services.nucleus.loadbalancer.server.port: "8080"
      # The host of every publicUrl.
      traefik.http.routers.nucleus.rule: Host(`maven.example.org`) || Host(`npm.example.org`)
      traefik.http.routers.nucleus.entrypoints: websecure
      # For certificates from ACME: traefik.http.routers.nucleus.tls.certresolver, with its name.
      traefik.http.routers.nucleus.tls: "true"
      # Anyone who gets through can read the anonymous repositories, so let only your own network in.
      traefik.http.routers.nucleus.middlewares: nucleus-clients
      traefik.http.middlewares.nucleus-clients.ipallowlist.sourcerange: 192.168.1.0/24
```

Start Nucleus, which creates the network `nucleus_front`. If Caddy ran before,
add `--remove-orphans`. Then let Traefik join that network, in its own compose
file. Nucleus believes only the container that is called `proxy` there:

```yaml
services:
  traefik:
    networks:
      default:
      nucleus:
        aliases: [proxy]

networks:
  nucleus:
    name: nucleus_front
    external: true
```

With the label `traefik.docker.allownonrunning`, clients get a 502 or a 500 from
Traefik while Nucleus restarts. Without it they also get a 404 for some seconds,
and Maven remembers that: later builds fail without asking again until its
update interval is over or they run with `-U`.

Leave two options of Traefik off: with the middleware `compress`, a client that
speaks HTTP/1.0 can take a cut-off file for a whole one, and with
`forwardedHeaders.insecure`, clients can forge their address. Leave `proxy` out
of the commands on this page and in [operations.md](operations.md).

Then check from another machine in your network:

```sh
name=maven.example.org
ask() { curl -s -o /dev/null -w '%{http_version} %{http_code}\n' "$@" "https://$name/"; }
```

1. `ask -H "Host: $name:8444"` prints `2 421`: Traefik reaches Nucleus, which
   refuses a wrong port. A 404 here is Traefik's own.
2. `ask` prints `2 404`, or `2 401` if the repository needs a token, is no OCI
   repository and its `publicUrl` has no path: Nucleus accepts a configured
   host. From outside your network it prints `2 403`.
3. After `ask -H 'X-Forwarded-For: 203.0.113.7'`, the last line of
   `docker compose logs nucleus` has the address of the machine that asked, not
   the forged one and not Traefik's.

The [checks](#check-the-installation) from the sixth to the eighth stay the
same, with `image=$(docker compose images -q postgres)`.

## The web UI

Nucleus has a read-only web UI, which is off until you turn it on. It answers on
a host name of its own, where the proxy asks for a login.
[Reading the web UI](operations.md#reading-the-web-ui) explains its pages.

Everyone who passes the login sees the same: how every repository is set up,
what its mirrors last answered and the paths, sizes and digests of everything
cached, also for repositories that need a token. Nobody gets a byte of a cached
file through the UI, and a token never opens it.

The proxy shows Nucleus that it asked for the login by sending a secret, the
proof, in the header `Nucleus-UI-Proof`. Without it, Nucleus could not tell a
request that passed the login from one that went around it. Nucleus has only the
proof's SHA-256.

Pick a host name that no `publicUrl` uses and give it an A record. Leave it out
of `PROXY_HOSTS`, since [ui.caddy](../deploy/ui.caddy) is a site of its own.
Caddy's own CA issues its certificate. With
[certificate files](#certificate-files), the certificate has to cover the name.

### Turn it on

Do this after [Install](#install), in `deploy/`. Make the proof and its hash:

```sh
proof="nucleus_ui_$(openssl rand -hex 32)"
printf 'proof:  %s\n' "$proof"
printf 'sha256: %s\n' "$(printf %s "$proof" | openssl dgst -sha256 -r | cut -d ' ' -f 1)"
unset proof
```

The hash goes into the section `ui` of `nucleus.yaml`, with the host name,
without a port. A copy of the example has that section, with a hash that lets
nobody in:

```yaml
ui:
  host: nucleus.example.org
  proofSha256: "the sha256 from above"
```

Make the password for the login and its hash, which this prints with every `$`
doubled, as Compose needs it. Keep the password in a password manager. Do not
choose one yourself: Caddy sets no limit on guesses and logs none of them.

```sh
password="$(openssl rand -hex 16)"
printf 'password: %s\n' "$password"
printf '%s\n' "$password" | docker compose exec -T proxy caddy hash-password |
  sed 's/\$/$$/g'
unset password
```

`compose.override.yaml` is about to hold the proof, so let nobody else read it:

```sh
touch compose.override.yaml && chmod 600 compose.override.yaml
```

Add to it:

```yaml
services:
  proxy:
    environment:
      # The host of ui.host.
      UI_HOST: nucleus.example.org
      # A name without spaces.
      UI_USER: admin
      # In single quotes, with every $ doubled.
      UI_PASSWORD_HASH: 'the hash from above'
      # The proof itself, not its hash.
      UI_PROOF: the proof from above
    volumes:
      - type: bind
        source: ./ui.caddy
        target: /etc/caddy/ui/ui.caddy
        read_only: true
        bind:
          create_host_path: false
```

Do not put these values into `.env`: Compose hands all of that file to Nucleus,
which is not to have the proof. Then apply both files. The first `up` recreates
the proxy, the restart makes Nucleus read `nucleus.yaml` again, and the last
command waits until it is healthy:

```sh
docker compose up -d &&
  docker compose restart nucleus &&
  docker compose up -d --wait
```

Then run the [checks](#check-the-installation), those of the UI included. A 421
on the UI's host after the login means that Nucleus has no section `ui` or
another `host` in it. If the page says that Nucleus got no proof, `UI_PROOF` and
`proofSha256` do not match.

Always write the `https://` in front of the UI's host. Nothing of the example
answers on port 80, where a browser may try first, so somebody else in your
network could, and ask for the password.

Every guess at the login takes the proxy much CPU time, half a second on one
machine. So whoever reaches the proxy can slow it down for the repositories too.

While the file is mounted, Caddy refuses its whole configuration if `UI_HOST`,
`UI_USER` or `UI_PASSWORD_HASH` is missing or empty, and then no repository is
reachable either: `docker compose logs proxy` has Caddy's reason. An empty
`UI_PROOF` only gets the UI a 403.

To replace the proof, make a new one, put it and its hash in the two places and
apply both files as above, which restarts both ends. To change the password,
put the new hash into `compose.override.yaml` and run
`docker compose up -d --wait`. To turn the UI off, take out what you added to
`compose.override.yaml` and the section `ui` of `nucleus.yaml`, and apply both
as above.

### With a proxy of your own

[ui.caddy](../deploy/ui.caddy) is for the example's Caddy, and
[below](#the-ui-with-traefik) is what Traefik needs. No other proxy's
configuration for the UI was tried. Make the proof, its hash and the section
`ui` as above, and restart Nucleus. The four `UI_` variables, the mount and the
hash of the password are for Caddy alone. Whatever the proxy, it has to:

- Ask for a login on the UI's host, over TLS.
- Set `Nucleus-UI-Proof` to the proof there, replacing what a client sent.
- Remove that header on every other site, and for unknown hosts.
- Refuse a malformed `Host` such as `nucleus.example.org:443[`. Nucleus takes it
  for that host, so a site without a login could pass it on. The same goes for a
  login that you put in front of a repository.
- Remove `Authorization` on the UI's host, which holds the login's password.
- Pass the path and the query unchanged, without a prefix: the UI is at the root
  of its host.

Everything else is as for the repositories, at the top of
[nucleus.example.yaml](nucleus.example.yaml). Then run the
[checks](#check-the-installation) from the ninth on, with `askui` without
`--cacert` and `--resolve`, and `image` as
[above](#a-proxy-of-your-own).

### The UI with Traefik

This adds the UI to the [example for Traefik](#a-proxy-of-your-own), and was
tried with Traefik 3.8.3. Make the proof, its hash and the section `ui` as
[above](#turn-it-on). Make the password and its hash like this, which again
prints the hash with every `$` doubled. This hash is quick to compute, so do not
choose the password yourself:

```sh
password="$(openssl rand -hex 16)"
printf 'password: %s\n' "$password"
printf '%s\n' "$password" | openssl passwd -apr1 -stdin | sed 's/\$/$$/g'
unset password
```

`compose.override.yaml` is about to hold the proof, so let nobody else read it:
`chmod 600 compose.override.yaml`. Add to the labels of Nucleus there:

```yaml
      traefik.http.routers.nucleus-ui.rule: Host(`nucleus.example.org`)
      traefik.http.routers.nucleus-ui.entrypoints: websecure
      # For certificates from ACME: traefik.http.routers.nucleus-ui.tls.certresolver, with its name.
      traefik.http.routers.nucleus-ui.tls: "true"
      # The login comes before the proof.
      traefik.http.routers.nucleus-ui.middlewares: nucleus-clients,nucleus-ui-login,nucleus-ui-proof
      # In single quotes, with every $ doubled.
      traefik.http.middlewares.nucleus-ui-login.basicauth.users: 'admin:the hash from above'
      traefik.http.middlewares.nucleus-ui-login.basicauth.removeheader: "true"
      # The proof itself, not its hash.
      traefik.http.middlewares.nucleus-ui-proof.headers.customrequestheaders.Nucleus-UI-Proof: the proof from above
      # The empty value removes the header.
      traefik.http.middlewares.nucleus-no-proof.headers.customrequestheaders.Nucleus-UI-Proof: ""
```

Replace the label with the middlewares of the repositories, so that no client
can send a proof through them. Every other router that leads to Nucleus needs
`nucleus-no-proof` too:

```yaml
      traefik.http.routers.nucleus.middlewares: nucleus-clients,nucleus-no-proof
```

The proof and the hash of the password show in Traefik's dashboard, in its API
and in its log at the level `DEBUG`, and in every tool that shows or exports the
labels of containers. Leave these off, or let only yourself in. Do not put the
two values into `.env` either, for the reason [above](#turn-it-on).

Apply the changes with `docker compose up -d --wait`. The new labels recreate
Nucleus, which then reads `nucleus.yaml` again. The
[checks](#check-the-installation) from the ninth on stay the same, with
`image=$(docker compose images -q postgres)` and, in place of the one in the
ninth, this `askui`:

```sh
askui() { curl -s -w '%{http_version} %{http_code}\n' "$@" "https://$ui/"; }
```

For the malformed host, the ninth prints `2 404` here, which is Traefik's own.

Apply a new proof or password with `docker compose up -d --wait` too. To turn
the UI off, take out the labels of the router `nucleus-ui` and of its
middlewares `nucleus-ui-login` and `nucleus-ui-proof`, and the section `ui` of
`nucleus.yaml`, and run that command again. The other labels can stay. Without
the one that defines `nucleus-no-proof`, Traefik answers every request for a
router that names it with a 404.

## Who can reach what

Only the proxy publishes a port: 443, on IPv4. Give the names an A record and no
AAAA record.

Clients that share an address share one client's limit of downloads. Rootless
Docker is not tested.

## Check the installation

Copy the root certificate out as [above](#caddys-own-ca). Set `name` to the host
of one `publicUrl` without a port. With certificate files, give `--cacert` their
CA, or drop it for a public one.

```sh
name=maven.example.org
address=$(docker compose port proxy 8443)
ask() { curl -s -o /dev/null --cacert ~/nucleus-ca.crt --resolve "$name:443:${address%:*}" \
  -w '%{http_version} %{http_code}\n' "$@" "https://$name/"; }
image=$(docker compose images -q proxy)
proxy=$(docker inspect -f '{{(index .NetworkSettings.Networks "nucleus_inbound").IPAddress}}' \
  "$(docker compose ps -q proxy)")
```

1. `docker compose ps`: all three run, Nucleus and postgres are healthy, and
   only the proxy publishes a port (`->`), on no address in `[ ]`. The start
   succeeded, and the port is open on IPv4 only.
2. `ask` prints `2 404`, or `2 401` if the repository needs a token, is no OCI
   repository and its `publicUrl` has no path: TLS works and Nucleus accepts a
   configured host.
3. `ask -H 'Host: unknown.example.org'` prints `2 421`: the proxy passes unknown
   hosts on and Nucleus refuses them.
4. A wrong port, with headers that would make Nucleus ignore it:

   ```sh
   ask -H "Host: $name:8444" -H 'X-Forwarded-Ssl: on' -H 'X-Forwarded-Port: 443'
   ```

   This prints `2 421`: the proxy removes them.
5. A forged client address, sent to the proxy from a container:

   ```sh
   docker run --rm --network nucleus_inbound --add-host "$name:$proxy" "$image" sh -c \
     "hostname -i; wget -qO /dev/null --no-check-certificate --header 'Host: $name' \
     --header 'X-Forwarded-For: 203.0.113.7' https://$name:8443/-/check-proxy"
   docker compose logs --since 10s nucleus | grep check-proxy
   ```

   `wget` reports the 404 or 401. The log line has the address that
   `hostname -i` printed: Nucleus takes the client's address from the proxy, and
   the proxy overwrites a forged one.
6. A forged client address, sent past the proxy:

   ```sh
   docker run --rm --network nucleus_front "$image" sh -c \
     "hostname -i; wget -qO /dev/null --header 'Host: $name' \
     --header 'X-Forwarded-For: 203.0.113.8' http://nucleus-front:8080/-/check-trust"
   docker compose logs --since 10s nucleus | grep check-trust
   ```

   The log line again has the container's address: Nucleus believes only the
   proxy.
7. The ports of Nucleus and PostgreSQL from the host. Every line ends in 7 or
   28: Nucleus listens for the proxy only, and nothing on the host reaches
   PostgreSQL.

   ```sh
   for ip in $(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' \
     $(docker compose ps -q nucleus postgres)); do
     for port in 8080 5432; do
       curl -s -m 2 -o /dev/null "http://$ip:$port/"; echo "$ip $port $?"
     done
   done
   ```

8. `docker compose exec nucleus stat -c '%a %u:%g' /var/lib/nucleus` prints
   `700 10001:10001`: only Nucleus's user can read the store.
9. With [the web UI](#the-web-ui) on, set `ui` to its host, and make up a proof
   of the right form:

   ```sh
   ui=nucleus.example.org
   forged="nucleus_ui_$(printf %064d 0)"
   askui() { curl -s --cacert ~/nucleus-ca.crt --resolve "$ui:443:${address%:*}" \
     -w '%{http_version} %{http_code}\n' "$@" "https://$ui/"; }
   askui -o /dev/null -H "Nucleus-UI-Proof: $forged"
   askui -o /dev/null -H "Nucleus-UI-Proof: $forged" -H "Host: $ui:443["
   ```

   This prints `2 401` and `2 400`: the proxy asks for a login, a client's proof
   does not stand in for it, and a malformed host does not get around it.
   Another proxy may refuse that host with another status, but a `403` or `200`
   means that it reached Nucleus.
10. With the login, for which `curl` asks:

    ```sh
    askui -u admin -H "Nucleus-UI-Proof: $forged" | grep -E '<title>|^2 '
    ```

    This prints `<title>Nucleus</title>` and `2 200`: the page arrives, and the
    proxy replaced the made-up proof, which Nucleus would refuse.
11. The same proof, sent past the proxy:

    ```sh
    docker run --rm --network nucleus_front "$image" sh -c \
      "hostname -i; wget -qO /dev/null --header 'Host: $ui' \
      --header 'Nucleus-UI-Proof: $forged' http://nucleus-front:8080/"
    docker compose logs --since 10s nucleus | grep 'request for the UI'
    ```

    `wget` reports the 403. The log line has the address that `hostname -i`
    printed, and not the value.
12. Open `https://` and the UI's host in a browser that trusts the certificate,
    with the console of its developer tools open, log in and follow `Cache`. The
    console reports no violation of the page's Content Security Policy, except
    perhaps for `/favicon.ico`, which some browsers ask for by themselves.

The checks do not cover every setting. Read a change to the Caddyfile, to
`ui.caddy` or to `compose.yaml` closely. No check would notice every site
without a login that sends the proof.

What the proxy does with content, such as cut-off downloads and ranges, has
[checks of its own](#check-content-through-the-proxy).

## Check content through the proxy

These checks are for the files in `deploy/`: run them after a change to the
Caddyfile, to `compose.yaml` or to the `Dockerfile`, and after a devkit bump.
They say nothing about a proxy of your own, nor about the web UI's site. They
start a stack of their own, the compose project `nucleus-check`, from those
files and the application as `make closure` left it. Its upstream is a program
that misbehaves on purpose. They leave your installation alone, but they need
port 443 on 127.0.0.1. A proxy that listens on every address of this machine
holds that port, as an installation without `PROXY_ADDRESS` does: stop it for
the time.

They also need `javac` of JDK 25, OpenSSL 3, a `curl` with HTTP/2, and half a
gigabyte under `deploy/checks/work/`. In the top directory of the checkout:

```sh
deploy/checks/up.sh baseline &&
  deploy/checks/checks.sh baseline
```

This takes about five minutes, and `checks.sh` ends with one line for each
check. With `baseline`, the Caddyfile as it is, every line has to say `PASS`:

- `start`: the stack is healthy, an unknown host gets a 421, a `.jar` and a
  `.pom` arrive whole, and the proxy compresses in `encode` alone.
- `wrong`: content that does not match its checksum never looks like a whole
  file. Over HTTP/2, 1.1 and 1.0, with and without `--compressed`, every
  download is cut off with an error of curl, or refused with a 502.
- `short`: the same for an upstream that closes after half of a file.
- `cache`: every request reaches Nucleus, so the proxy keeps nothing.
- `range-jar` and `range-pom`: a range of content that is still arriving gets
  all of it with a 200 and `no-store`, and afterwards a 206, and Nucleus answers
  each of these requests itself.
- `silence`: an answer whose first byte comes after 80 seconds arrives whole.
  Nucleus can be silent for far longer ([Long waits](#long-waits)), which this
  does not try.
- `busy`: Nucleus's 503 with `Retry-After` reaches the client.

Then run the control, which takes as long, and remove the stack:

```sh
deploy/checks/up.sh encode &&
  deploy/checks/checks.sh encode
deploy/checks/down.sh
```

`encode` is a control and not a setting to use: it adds `encode gzip zstd` to
the Caddyfile of that stack alone. `wrong` and `short` then have to say `FAIL`,
for a `.pom` over HTTP/1.0 with `--compressed`: the proxy compresses it and
drops its length, so curl takes the cut-off file for a whole one. The other
lines still say `PASS`. This shows that these two checks notice, and it is why
the Caddyfile does not compress.

For a line that says something else, the headers and bodies of every request are
in `deploy/checks/work/runs/`, and what the services printed is beside it: in
`services-baseline.log` and `services-encode.log`, or in
`services-unfinished.log` after a start that failed. `down.sh` removes the stack
with its volumes and the two images that it built. `deploy/checks/work/` stays,
with a throwaway key and the password of a database that is gone: delete it once
you have read what you need.

Tried on 2026-12-26 with Caddy 2.11.9 and curl 8.14.1: `baseline` passed, and
`encode` failed in just that way.

## Health

`docker compose ps` shows it. Nucleus is healthy once its start is finished and
it answers. It stays healthy if the database fails later: PostgreSQL's own check
shows that. Docker does not restart an unhealthy container.

## Memory

Java takes at most a quarter of the machine's memory for its heap. Most content
passes in small pieces. Of a JSON blob of a container image Nucleus holds one
value at a time, up to 16 MiB; the longest found in 161 of them had 227 KB.

Nucleus keeps the page of a PyPI project in memory for a minute after it asked
the index for it: up to `limits.pypiPages` for each repository, 64 MiB unless
that is set, and none above 16 MiB or above that limit. It drops the older ones
when it next fetches a page or looks up a new file there, so an idle repository
can hold them for longer. A page that a download still needs takes up to 16 MiB
as well, and up to 16 downloads run at once for one upstream, unless
`downloads.perUpstream` says otherwise. That makes 256 MiB for one upstream at
the most, which is rare: of 2,904 pages on pypi.org, 150 had more than 1 MiB.

It also holds the HTML page of a project while it writes it: one of 14 MB needed
a heap of 56 MB, and up to 16 of these too are written at once. Only clients
that ask for no JSON get that page, such as pip 22.1.2.

If many clients share a small machine, allow a larger heap in
`compose.override.yaml`:

```yaml
services:
  nucleus:
    environment:
      JAVA_TOOL_OPTIONS: -XX:MaxRAMPercentage=50
```

Nucleus reads each new `Packages` of an apt repository. For the largest
measured, with 64,755 packages, that takes about a second and some 30 MB, and up
to 65 MB more for one that was packed with `xz -9`. Up to `limits.lookUps` are
read at once: unless that is set, half as many as there are processors, and at
least one.

Nucleus does not compare any of this with the heap. Too much shows only under
load, when Java runs out of memory. So before you change one of `limits` or
allow more downloads, add up:

- `limits.pypiPages` for each PyPI repository;
- 16 MiB, or `limits.pypiPages` where that is less, for each download that can
  run at once from their upstreams;
- if you serve apt, 100 MB for each of `limits.lookUps`.

Stay well below the heap: the HTML pages come on top, and so does everything
else. With one PyPI repository, apt and 4 processors, the defaults come to about
540 MB, which is the whole heap of a machine with 2 GB. If memory is short, set
`limits.pypiPages` below 16 MiB, since only then do the downloads take less too:
with 4 MiB, the first two come to about 70 MB instead of 340 MB.

## Long waits

Nucleus ends a connection on which nothing moved for 30 minutes, also while it
still works on the answer. Content without a declared length sends nothing until
all of it is verified, so a very large one can hit this. The download goes on
within its limits, so ask again later.

## Upgrade

The new container starts with an empty log, so look for
[security events](operations.md#security-events-from-fetching) in the old one
first. [Back up](operations.md#backup), and read the notes of the release.

With the image of a release, check out the new tag, or replace the tracked files
of `deploy/` by those of its source archive. Check its image and name it in
`compose.override.yaml`, both as under [Install](#install). Then in `deploy/`:

```sh
chmod 644 Caddyfile ui.caddy &&
  docker compose up -d --wait &&
  docker compose restart proxy
```

With an image of your own, in the top directory of a checkout of `main`:

```sh
git pull &&
  make closure &&
  cd deploy &&
  chmod 644 Caddyfile ui.caddy &&
  docker compose up -d --build --wait &&
  docker compose restart proxy
```

Then run the [checks](#check-the-installation). With an image of your own, run
those of [content](#check-content-through-the-proxy) too after a change to a
file in `deploy/` or a devkit bump.

Compose stops the old Nucleus, which breaks off running downloads, before it
starts the new one. A repository whose format the old version accepted but did
not serve yet starts to serve. The new version can refuse a deny rule that the
old one took, in any repository: it then does not start, and the log names the
file, the line and the key of the first such rule. Or it starts and warns about
one. Either most likely [covered
nothing](operations.md#denying-a-package-or-a-file), so look for both with
`docker compose logs nucleus | grep deniedPaths`, and correct one that is wrong
rather than take it out. Migrations of the database only go forward. So to
return to an older version, get its files and its image as for an upgrade, or
build it as its own copy of this page says. Then run
`chmod 644 deploy/Caddyfile`, and the same for `deploy/ui.caddy` if it has one.
If it has none, take the UI out of `compose.override.yaml`. Then
[restore](operations.md#restore) the backup made before the upgrade,
`nucleus.yaml` included, and restart the proxy.
