# ADR-0071: Deploy Newsreel on one server with Docker Compose, Caddy as the only public entry

- **Status:** Proposed
- **Date:** 2026-10-12
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0068](0068-front-end-in-newsreel-web-with-astro.md) (one origin, the front end), [ADR-0059](0059-operator-port-for-dead-letters.md) (the operator port), [ADR-0049](0049-daily-news-backup.md) (backups), [ADR-0045](0045-metrics-and-alerting.md) (metrics and alerts), [ADR-0066](0066-image-build-cache-in-github-actions.md) (images are never published)

## Context

Newsreel has never been deployed. Everything runs from `docker-compose.yml`, which calls
itself "not a production setup", although it already behaves like one in the ways that
matter:

- **every published port is bound to 127.0.0.1,** because Kafka and Cassandra have no
  authentication and Docker's publishing bypasses host firewalls;
- **logs are capped** (3 files of 10 MB per service), and every service has a memory limit;
- **the tables that can't be rebuilt are backed up daily** (ADR-0049), and alerts exist for
  the pipeline and the backup (ADR-0045, ADR-0053).

The new front end (newsreel-web, ADR-0068) needs:

- **one origin:** a reverse proxy sends `GET /api/*` to the read API and everything else to
  Astro, so the browser never needs CORS and the read API is never exposed directly;
- **the operator port, 8082, never public** (ADR-0059);
- **HTTPS with HSTS:** `ResponseHeadersFilter` leaves HSTS to "the TLS reverse proxy in
  front of this service";
- **a log policy the privacy page can state:** the site sets no cookies and runs no
  analytics, and its privacy page promises that the server's technical logs are deleted
  after 14 days.

The owner chose a single server running Docker Compose (2026-10-12). Kafka and Cassandra
need a home either way, and on a managed platform they are the expensive part.

**Not in scope:** the provider, the server's size and the domain name. They are filled in
when this is carried out, which is why this record is proposed.

## Decision

**Run the whole stack on one Linux server with Docker Compose. Caddy is the only service
listening on a public interface (80 and 443); everything else stays on 127.0.0.1 or on the
Compose network only.**

- **A production override, `docker-compose.prod.yml`,** layered on the existing file
  (`docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d`). It adds:
  - **`web`:** newsreel-web's image (`node ./dist/server/entry.mjs`, non-root), with
    `API_URL=http://read-api:8080` and `SITE_URL=https://<domain>`. Not published.
  - **`caddy`:** the official Caddy image, publishing `80` and `443`, with its certificates
    in a volume.
- **Caddy's rules,** the production version of newsreel-web's `dev/Caddyfile`:
  - automatic HTTPS for the domain (Let's Encrypt), HTTP redirected to HTTPS;
  - `GET`/`HEAD` on `/api/*` and `/health` go to `read-api:8080`; any other method there is
    `405`;
  - everything else goes to `web:4321`;
  - nothing is ever routed to `8082`;
  - `Strict-Transport-Security: max-age=31536000` on every response; every other security
    header stays where it is set today (the read API's filter and Astro's middleware).
- **Logs:** Caddy writes an access log (client IP, method, path, status, user agent, time)
  to a file it rolls daily, keeping **14 days** (`roll_keep_for 336h`). The other services'
  logs stay capped as today. No log is shipped anywhere.
- **What stays private:** Kafka, Cassandra, the read API (8080, 8082), Prometheus,
  Alertmanager and Grafana keep their 127.0.0.1 bindings and are reached over SSH tunnels,
  as the Compose file already says. The firewall allows 22, 80 and 443 only.
- **Releases:** the server builds the images from a tagged commit of each repository
  (images are never published, ADR-0066), then `docker compose up -d`. A release is a tag
  and a pull on the server: check out the same release tag in newsreel and in newsreel-web
  (`WEB_DIR`), then `up -d --build`.
- **Backups:** the daily archive under `./backups` (ADR-0049) is copied off the server
  every day, so a lost disk loses at most a day of news. The `offsite-copy` service
  (`ops/offsite-copy.sh`, rclone) mirrors `backups/`, `exclusions/`, `replies/` and `.env`
  to an encrypted remote in the EU (`deploy/rclone/README.md`); production doesn't start
  without `OFFSITE_REMOTE`. A restore gives each row the time it has left of its two years
  (ADR-0077) and leaves out what the exclusions file removes (ADR-0075).
- **Monitoring and alerts** (ADR-0045) run in production without `--profile`, and must
  notify someone: production doesn't start without `ALERTMANAGER_CONFIG` (the Discord
  configuration). Prometheus runs on the same server, so an outside uptime check on
  `https://<domain>/health`, which stays public for that reason, covers the server itself.
- **Rate limits:** none at launch. Caddy has none built in, and a plugin means a custom
  build; the access log is watched, and `caddy-ratelimit` is added if abuse appears.
- **Memory:** the services' caps add up to about 6.4 GB with monitoring, so the 8 GB server
  gets 2 GB of swap, and `docker stats` is checked in the first week.

## Consequences

### Positive

- **One origin, as ADR-0068 requires,** with TLS and HSTS handled by Caddy, and no CORS.
- **Nothing new to operate:** the same Compose file runs locally and on the server; the
  override only adds two services.
- **The cheapest setup that holds Kafka and Cassandra,** and the privacy page's promises
  (no cookies, logs kept 14 days) are enforced by configuration.

### Negative

- **A single server is a single point of failure.** A hardware or provider outage takes the
  site down until it's restored from the backups. Acceptable for a new site; revisit with
  traffic.
- **Memory is tight.** Kafka (1 GB), Cassandra (1.5 GB), the read API (512 MB), the
  consumers, the producer, the monitoring and the two new services must fit with room for
  the page cache: plan at least 8 GB, and check real use in the first week.
- **Building images on the server** costs CPU during a release and needs the build tools
  there.

### Neutral

- The Compose file's header ("not a production setup") is updated when the override lands.
- `SITE_URL` must be the public `https://` address, for canonical links and `og:image`.

## Alternatives considered

### A managed platform (Fly.io, Render) for the site and read API

Simple for the two web services, but Kafka and Cassandra would need managed services or a
server anyway, at a higher cost, and the one-origin routing would span providers. Not
chosen by the owner.

### Kubernetes

Rolling deploys and self-healing, at the price of a cluster to run for a dozen containers on
one machine. Out of proportion today.

### nginx instead of Caddy

Just as capable, but certificates need certbot and its renewal job, and the configuration
is longer. Caddy already serves the same routing locally (newsreel-web's `dev/Caddyfile`).

## Verification (when carried out)

- From outside the server: only 22, 80 and 443 answer; `https://<domain>/api/news` answers,
  `:8080`, `:8082`, `:9042` and `:9092` don't.
- `POST /api/news` is `405`; `/api/dead-letters` is `404` on the public origin.
- Every response carries HSTS; pages carry the CSP; the newsreel-web CSP check passes behind
  the real Caddy.
- Caddy's log directory holds at most 14 days of files.
- A restore from an off-server backup is tested once, and a restored row keeps a TTL
  (`SELECT TTL(title) FROM newsreel.example LIMIT 1` is not null).
- `docker compose run --rm offsite-copy now` succeeds once, and the remote holds
  `backups/`, `exclusions/`, `replies/` and `env/`.
- A test alert reaches the Discord channel; the outside uptime check is set up.
- Production starts on an empty Cassandra, so every news row has its two-year TTL.
