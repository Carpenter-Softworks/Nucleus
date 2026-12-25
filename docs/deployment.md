# Deployment

nucleus, PostgreSQL and Caddy as a TLS proxy run on one machine from
[deploy/compose.yaml](../deploy/compose.yaml). nucleus is pre-alpha and serves
no repository yet, so a configured host answers 404. No image is published: you
build it yourself.

## Requirements

- Docker Engine 28.0 or later, which the isolated networks need, with Compose.
- What [Building](../README.md#building) lists.

## Install

Build the application in the checkout:

```sh
make install
```

Run every command from here on in `deploy/`, in bash: without `-f`, Compose
reads `compose.override.yaml` only there. Put your own changes into that file,
so that the tracked files stay as they are.

```sh
cd deploy
(umask 077 && printf 'QUARKUS_DATASOURCE_PASSWORD=%s\n' "$(openssl rand -hex 32)" >.env)
cp ../docs/nucleus.example.yaml nucleus.yaml
chmod 644 nucleus.yaml Caddyfile
```

The containers can read these two files only if everyone may. `nucleus.yaml`
holds no secrets.

Add to `.env`:

- `PROXY_HOSTS`: the host of every `publicUrl`, separated by spaces. Caddy's own
  CA issues certificates for these names.
- The tokens for upstreams that `nucleus.yaml` names, such as
  `DOCKERHUB_TOKEN`. Compose reads `$` as a variable, so put a value that has
  one in single quotes. Keep the database password to letters and digits.

Edit `nucleus.yaml`: its comments describe every key. Leave `store.directory` at
`/var/lib/nucleus`. Then build the image and start:

```sh
docker compose up -d --build
```

### The database password

PostgreSQL takes the password from `.env` only when it creates its volume. To
change it later, set the new one in PostgreSQL, which asks for it twice, then
write it to `.env` and apply it:

```sh
docker compose exec postgres psql -X -U nucleus -c '\password' nucleus
docker compose up -d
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
empty. Apply it with `docker compose up -d`. After a renewal, run
`docker compose restart proxy`.

Caddy never asks a public CA itself. For a public name, an ACME client on the
host can write these files, with a DNS challenge.

## Who can reach what

Only the proxy publishes a port: 443, on IPv4. Give the names an A record and no
AAAA record.

Until [#13](https://github.com/Carpenter-Softworks/Nucleus/issues/13), nucleus
has no logins. Whoever reaches the proxy can use every repository, those with
private upstreams included. Keep it off the internet. A port that Docker
publishes bypasses ufw.

Clients that share an address share one client's limit of downloads. Requests
from the Docker host to `127.0.0.1` are logged with the address of a Docker
network's gateway. Rootless Docker is not tested.

## Check the installation

Copy the root certificate out as [above](#caddys-own-ca). Set `name` to the host
of one `publicUrl` without a port. With certificate files, give `--cacert` their
CA, or drop it for a public one.

```sh
name=maven.example.org
ask() { curl -s -o /dev/null --cacert ~/nucleus-ca.crt --resolve "$name:443:127.0.0.1" \
  -w '%{http_version} %{http_code}\n' "$@" "https://$name/"; }
image=$(docker compose images -q proxy)
proxy=$(docker inspect -f '{{(index .NetworkSettings.Networks "nucleus_inbound").IPAddress}}' \
  "$(docker compose ps -q proxy)")
```

1. `docker compose ps`: all three run, nucleus and postgres are healthy, and
   only the proxy has a published port (`->`). The start succeeded.
2. `ask` prints `2 404`: TLS works and nucleus accepts a configured host.
3. `ask -H 'Host: unknown.example.org'` prints `2 421`: the proxy passes unknown
   hosts on and nucleus refuses them.
4. `ask -H "Host: $name:8444"` prints `2 421`: the proxy removes
   `X-Forwarded-Proto`, with which nucleus would ignore the port.
5. `ask -H 'X-Forwarded-Port: 444'` prints `2 404`: the proxy removes this
   header too.
6. A forged client address, sent to the proxy from a container:

   ```sh
   docker run --rm --network nucleus_inbound --add-host "$name:$proxy" "$image" sh -c \
     "hostname -i; wget -qO /dev/null --no-check-certificate --header 'Host: $name' \
     --header 'X-Forwarded-For: 203.0.113.7' https://$name:8443/check-proxy"
   docker compose logs nucleus | grep check-proxy
   ```

   `wget` reports the 404. The log line starts with the address that
   `hostname -i` printed: nucleus takes the client's address from the proxy, and
   the proxy overwrites a forged one.
7. A forged client address, sent past the proxy:

   ```sh
   docker run --rm --network nucleus_front "$image" sh -c \
     "hostname -i; wget -qO /dev/null --header 'Host: $name' \
     --header 'X-Forwarded-For: 203.0.113.8' http://nucleus-front:8080/check-trust"
   docker compose logs nucleus | grep check-trust
   ```

   The log line again starts with the container's address: nucleus believes only
   the proxy.
8. Port 8080 from the host, on each address of nucleus. No line ends in 0:
   nucleus listens for the proxy only.

   ```sh
   for ip in $(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' \
     "$(docker compose ps -q nucleus)"); do
     curl -s -m 3 -o /dev/null "http://$ip:8080/"; echo "$ip $?"
   done
   ```

9. `docker compose exec nucleus stat -c '%a %u:%g' /var/lib/nucleus` prints
   `700 10001:10001`: only nucleus's user can read the store.
10. `docker compose exec postgres ip route` prints no line that starts with
    `default`: PostgreSQL has no way to the internet.
11. Both containers show `true [ALL] [no-new-privileges:true]` and
    `unless-stopped local`, nucleus also `10001:10001`: the containers keep
    their limits.

    ```sh
    docker inspect $(docker compose ps -q nucleus proxy) -f '{{.Name}} {{.Config.User}}
    {{.HostConfig.ReadonlyRootfs}} {{.HostConfig.CapDrop}} {{.HostConfig.SecurityOpt}}
    {{.HostConfig.RestartPolicy.Name}} {{.HostConfig.LogConfig.Type}}'
    ```

No check notices the loss of these lines in the Caddyfile: `cert_issuer`,
`ocsp_stapling`, `compression off`, and the removal of `Forwarded` and
`X-Real-IP`.

Content through the proxy, such as cut-off downloads and ranges, is not tested
yet. That is part of
[#22](https://github.com/Carpenter-Softworks/Nucleus/issues/22).

## Health

`docker compose ps` shows it. nucleus is healthy once its start is finished and
it answers. It stays healthy if the database fails later: PostgreSQL's own check
shows that. Docker does not restart an unhealthy container.

## Long waits

nucleus ends a connection on which nothing moved for 30 minutes, also while it
still works on the answer. Content without a declared length sends nothing until
all of it is verified, so a very large one can hit this. The download goes on
within its limits, so ask again later. A longer
`quarkus.http.idle-timeout` also lets a client that stops reading keep its place
that much longer.

## Upgrade

[Back up](operations.md#backup), then in the checkout:

```sh
git pull
make install
cd deploy
docker compose up -d --build
```

Compose stops the old nucleus before it starts the new one. Migrations of the
database only go forward, so to return to an older version you also have to
[restore](operations.md#restore) the backup made before the upgrade.
