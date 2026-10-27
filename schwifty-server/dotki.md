# Dotki on Schwifty

Source and image builds: [IRus/dotki](https://github.com/IRus/dotki).
The Linux ARM64 container is published to `ghcr.io/irus/dotki:main`. Kinetica
is downloaded and built from its checked lockfile by that workflow; no sibling
source checkout or local application image is required on the deployment host.

## Runtime

The existing Cloudflare Tunnel routes `dotki.heapyhop.com` to `http://dotki:8080`
on the `schwifty` network. No host port is published. The container runs as
UID/GID 65532, with a read-only root filesystem and writable `/tmp` and `/data`.
Resource limits remain 768 MiB, 2 CPUs and 128 PIDs. The image provides `/health`.
Kodkod updates the `main` image and handles unhealthy-container restarts.

The existing `dotki-data` volume contains `/data/dotki.sqlite` and must be preserved.
Active rooms are in memory and reset on restart; archived sessions remain in SQLite.

## Update and verify

1. Wait for the source workflow to publish the updated `main` image.
2. Back up the live SQLite database consistently before replacing the container:

```sh
docker exec dotki sqlite3 /data/dotki.sqlite ".backup '/data/dotki-backup.sqlite'"
mkdir -p /home/pi/backups
docker cp dotki:/data/dotki-backup.sqlite "/home/pi/backups/dotki-$(date +%Y%m%d-%H%M%S).sqlite"
```

Keep this backup outside the Git checkout. From the server's `schwifty-server`
directory, update only this service:

```sh
docker compose config -q
docker compose pull dotki
docker compose up -d --no-deps --no-build dotki
docker compose exec -T dotki curl -fsS http://127.0.0.1:8080/health
docker compose exec -T dotki sqlite3 -readonly /data/dotki.sqlite 'PRAGMA integrity_check;'
curl -fsS -o /dev/null https://dotki.heapyhop.com/
```

Expected results: `dotki-native: ok`, SQLite `ok`, and HTTP 200 for the public page.
CI additionally checks the packaged web assets and SQLite persistence using an
isolated temporary volume. No production games are created by these checks.

## Rollback

Restore the previous image reference and recreate only `dotki`, preserving the
volume. The first registry-image transition can be rolled back to the existing
`dotki:20261026-sqlite-edge-arm64` image with `--pull never`; keep that local image
until the registry image has been verified in production. Never remove the
`dotki-data` volume during an image update or rollback.

Historical deployment backups are archived outside the checkout in
`/home/pi/backups/schwifty-cleanup-20261027/retired/`, including
`compose.yaml.before-dotki-sqlite-20261026-153127` and
`compose.yaml.before-dotki-hard3s-20261026-141404`. They are historical references;
restore only the Dotki service when rolling back, preserving other service changes.
