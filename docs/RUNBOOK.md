# Runbook — Hetzner Cloud

One VM runs Postgres, the API, and Caddy. GitHub Actions builds the image and SSHes in to roll it forward. Flyway runs when the app starts. Backups are a nightly encrypted dump in EU Cloudflare R2.

This is the operator guide. Dummy values in git are not the server's `.env`.

## Size

| Plan | Shape | Use |
|---|---|---|
| CX23 | 2 vCPU, 4 GB, about €5.99/month | The size this stack expects |
| CPX12 | 1 vCPU, 2 GB | Smaller than the app limit plus Postgres. Do not use it with `compose.prod.yaml` as written |

The app container limit is `1536m`. `JAVA_TOOL_OPTIONS` sets `MaxRAMPercentage=75`, so the heap is about 1.1 GB. Postgres and Caddy need the rest of the VM. Pick a German location (Falkenstein or Nuremberg) or Helsinki so the disk stays in the EU. Set the server clock to UTC (`timedatectl set-timezone UTC`) so backup timestamps and retention match.

## 1. Provision the server

1. Create an Ubuntu 24.04 CX23. Add your own SSH public key. Do not enable a root password.
2. Note the public IPv4. SSH in once and confirm the host key against the Hetzner console before you trust it.
3. Copy this repo onto the server (HTTPS, public repo) and run the setup script as root:

```bash
git clone https://github.com/developer-havlicektomas-dev/ai-study-guide-backend.git /opt/ai-study-guide
cd /opt/ai-study-guide
bash deploy/server-setup.sh
```

The script is safe to run again. It installs Docker Engine, the Compose plugin, `awscli`, and `openssl`. It turns on unattended security upgrades. It sets UFW to deny incoming except `22/tcp`, `80/tcp`, `443/tcp`, and `443/udp`. It writes `/etc/ssh/sshd_config.d/99-studyguide-hardening.conf` so password login is off and root cannot use a password (keys still work). Kernel updates are not applied until you reboot; check `/var/run/reboot-required`.

If SSH is not on port 22, allow that port in the script before you run it. Otherwise UFW will drop your session.

4. Create the deploy user and give it Docker. GitHub Actions uses this user. It does not need a password.

```bash
adduser --disabled-password --gecos "" deploy
usermod -aG docker deploy
install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
# paste the GitHub Actions public key:
install -m 600 -o deploy -g deploy /dev/null /home/deploy/.ssh/authorized_keys
chown -R deploy:deploy /opt/ai-study-guide
```

`DEPLOY_PATH` below is `/opt/ai-study-guide`. The systemd units use that path. Change both unit files if you install somewhere else.

## 2. DNS

Create an A record for the API hostname (and AAAA if you have a public IPv6) pointing at the VM. Caddy requests a certificate for `API_DOMAIN` on first start. Wait until the name resolves to this server before the first `docker compose up`. Port 80 must be reachable from the internet for the HTTP challenge. UFW already allows it.

## 3. Server environment

```bash
cd /opt/ai-study-guide
sudo -u deploy cp deploy/.env.prod.example .env
sudo -u deploy chmod 600 .env
```

Edit `.env` and replace every `dummy` value. The file stays on the server. It is git-ignored. Compose reads it for interpolation and the app reads it via `env_file`. systemd's backup unit reads the same file, so keep `KEY=value` lines with no `export`.

Set at least:

| Variable | Production value |
|---|---|
| `API_DOMAIN` | the DNS name from the step above |
| `DB_PASSWORD` | long random password. The Postgres role is `ai_study_guide` |
| `OPENAI_API_KEY` | the real key |
| `LLM_ENVIRONMENT` | `PROD` |
| `LOG_FORMAT` | `json` |
| `MANAGEMENT_SERVER_PORT` | `8081` |
| `MANAGEMENT_ENDPOINTS` | `health,info,prometheus` |
| `FIREBASE_PROJECT_ID` | the Firebase project, or empty to leave ID tokens off |
| `CONSENT_EXEMPT_DEV_CALLERS` | `false` |
| `DEV_API_KEY` | blank, unless you mint a key on purpose |
| `SAFETY_ID_SALT` | long random HMAC key |
| RevenueCat variables | dashboard values, or leave the webhook auth as a reject-all placeholder until the project exists |
| `BACKUP_PASSPHRASE` | long random passphrase. Store a copy in the password manager |
| `R2_*` | EU bucket credentials. The endpoint is `https://<R2_ACCOUNT_ID>.eu.r2.cloudflarestorage.com` |
| `RETENTION_INACTIVE_MONTHS` | confirm the number before launch. The default `12` is a placeholder |

`compose.prod.yaml` overrides `DB_URL` to `jdbc:postgresql://postgres:5432/ai_study_guide`, forces `LLM_ENVIRONMENT` and `LOG_FORMAT` when those are unset, and sets the management port. Postgres has no published port. The API port 8080 is reachable only from Caddy on the Docker network. Port 8081 is published on `127.0.0.1` of the host.

The Docker network is named `internal`. It is a normal bridge, not Compose `internal: true`. Postgres is still unreachable from the internet because it has no host port. The app and Caddy need outbound access for OpenAI, Firebase's signing keys, RevenueCat, and Let's Encrypt.

## 4. GitHub Actions secrets

Repository → Settings → Secrets and variables → Actions. Create these on the repository that runs `.github/workflows/deploy.yml`:

| Secret | Value |
|---|---|
| `DEPLOY_HOST` | server IPv4 or DNS |
| `DEPLOY_USER` | `deploy` |
| `DEPLOY_SSH_KEY` | the private key that matches `authorized_keys`. The whole PEM, including the BEGIN and END lines |
| `DEPLOY_PATH` | `/opt/ai-study-guide` |

The workflow's `GITHUB_TOKEN` pushes the image to GHCR and is passed to the server for one `docker login`. It is not stored in the repo. The package is private to the repository by default.

Do not put `OPENAI_API_KEY`, `DB_PASSWORD`, or the backup passphrase in GitHub. Those live only in the server `.env`.

## 5. First deploy

Confirm DNS, then run the **deploy** workflow by hand (Actions → deploy → Run workflow). Leave `image_tag` empty to tag the image with the commit SHA and with `latest`. Leave `skip_tests` off.

The workflow:

1. Runs `./gradlew build -PskipLive` unless `skip_tests` is true.
2. Builds the Dockerfile and pushes `ghcr.io/<repository>:<sha>` and `:latest`.
3. SSHes to the server, checks out that commit, logs in to GHCR, pulls the app image, and runs `IMAGE_TAG=<sha> docker compose -f compose.prod.yaml up -d`.
4. Waits until `http://127.0.0.1:8081/actuator/health/readiness` returns 200 and `"status":"UP"`.

The first run trusts the server host key (`StrictHostKeyChecking=accept-new`). Compare it with the Hetzner console if you have not already.

On the server, after it finishes:

```bash
curl -fsS http://127.0.0.1:8081/actuator/health/readiness
docker compose -f compose.prod.yaml ps
```

Public checks go through Caddy:

```bash
curl -fsS "https://$API_DOMAIN/api/v1/plans"
```

`/actuator/health` is not on 443 in this layout. Health, liveness, readiness, info, and Prometheus are on the management port. Caddy proxies `app:8080` only.

### Flyway and the vector extension

The app migrates on startup. `V1__app_user_api_key.sql` runs `CREATE EXTENSION IF NOT EXISTS vector`. The Compose database user is the superuser the `pgvector/pgvector:pg17` image creates, so that statement is allowed. You do not run Flyway or the extension command by hand.

Watch the first boot if you want the migration log:

```bash
docker compose -f compose.prod.yaml logs -f app
```

## 6. Smoke

From the server, with a real API key that belongs to a user on this database (mint one in a shell you do not commit, or sign in with Firebase and use a token instead by editing the script's header):

```bash
BASE_URL="https://$API_DOMAIN" \
MANAGEMENT_URL=http://127.0.0.1:8081 \
API_KEY='the key' \
deploy/smoke.sh
```

`SMOKE_SKIP_LLM=true` stops after the pasted note is `READY`. It still checks health, the 401, export, and delete. The full script also calls `POST /api/v1/study-sets` and `POST /api/v1/ask`, which spend the OpenAI budget.

## 7. Rollback

Images are tagged with the full commit SHA. `latest` moves on every deploy. Roll back by pinning the previous SHA, not by retagging:

```bash
cd /opt/ai-study-guide
IMAGE_TAG=<previous-40-char-sha> docker compose -f compose.prod.yaml up -d app
curl -fsS http://127.0.0.1:8081/actuator/health/readiness
```

The previous image is still on the VM unless you have pruned it. Flyway does not roll schema backward. If the bad release ran a migration, restore a backup (below) or ship a forward migration. Do not deploy a git commit that is older than a migration the database already applied.

## 8. Backups and restore

Install the timer once, as root:

```bash
cp /opt/ai-study-guide/deploy/systemd/studyguide-backup.service /etc/systemd/system/
cp /opt/ai-study-guide/deploy/systemd/studyguide-backup.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now studyguide-backup.timer
systemctl start studyguide-backup.service   # one run now, rather than waiting for 03:15
journalctl -u studyguide-backup.service -n 50 --no-pager
```

The timer fires at 03:15 UTC with up to 15 minutes of random delay (`RandomizedDelaySec=15m`). `deploy/backup.sh` runs `pg_dump --format=custom` inside the Postgres container, encrypts with `openssl enc -aes-256-cbc -pbkdf2 -iter 600000`, and uploads to `s3://<R2_BUCKET>/postgres/ai-study-guide-<timestamp>.dump.enc` on the EU endpoint. Objects older than `BACKUP_RETENTION_DAYS` (default 30) are deleted.

A local dry run that never talks to R2:

```bash
BACKUP_TARGET_DIR=/var/tmp/studyguide-backups deploy/backup.sh
```

`BACKUP_PG_MODE=local` uses `pg_dump` on the host with `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, and `PGPASSWORD`. The default mode is `docker`.

### Restore test (do this before launch, and after the first real backup)

Stop the app so `--clean` is not fighting live connections. This command replaces objects in the database you name. `--yes` is required. Without it the script exits before it reads the file.

```bash
cd /opt/ai-study-guide
docker compose -f compose.prod.yaml stop app
set -a
. ./.env
set +a
deploy/restore.sh --yes \
  "s3://${R2_BUCKET}/postgres/ai-study-guide-YYYYMMDDTHHMMSSZ.dump.enc" \
  ai_study_guide
docker compose -f compose.prod.yaml start app
```

A local file works in place of the `s3://` URI. The script decrypts with `BACKUP_PASSPHRASE`, runs `pg_restore --clean --if-exists --no-owner --no-privileges`, and prints the extensions and the public tables. It exits non-zero if `vector` is missing. `pg_restore` exit code 1 is warnings (a fresh object that `--clean` could not drop) and the script continues to the summary.

Practice once against a throwaway database name you have created (`CREATE DATABASE restore_test`) before you point it at `ai_study_guide`.

## 9. Secret rotation

Change the server `.env`, then recreate the app container (`docker compose -f compose.prod.yaml up -d app`) unless the table says otherwise. Never commit the new value.

| Secret | Where else it lives | Rotation |
|---|---|---|
| `DB_PASSWORD` | Postgres role `ai_study_guide` | `ALTER USER ai_study_guide PASSWORD '…'` inside the container, then update `.env`, then recreate `app`. A backup taken before the change still restores |
| `OPENAI_API_KEY` | OpenAI dashboard | Create a new key, update `.env`, recreate `app`, delete the old key |
| `DEV_API_KEY` | hashed in `api_key` at startup | Leave blank in production. If you set one, replace it and recreate `app`. The old hash remains until you revoke that row |
| `SAFETY_ID_SALT` | OpenAI sees only the HMAC | Update `.env` and recreate `app`. Old safety identifiers will not match new ones. That is expected |
| `REVENUECAT_WEBHOOK_AUTH` | RevenueCat webhook form | Change both sides, then recreate `app`. Until they match, webhooks are 401 |
| `REVENUECAT_WEBHOOK_HMAC_SECRET` | RevenueCat signing secret | Same as the auth header. A dashboard rotation invalidates the old secret immediately |
| `REVENUECAT_SECRET_API_KEY` | RevenueCat secret key | Create a new secret key, update `.env`, recreate `app`, revoke the old key |
| `REVENUECAT_PROJECT_ID` | not a secret | Update `.env` if the project changes |
| `FIREBASE_PROJECT_ID` | not a secret | Update `.env` if the project changes |
| `BACKUP_PASSPHRASE` | password manager, every object it encrypted | Write the new passphrase into `.env`. Keep the old passphrase until every object encrypted with it has aged out of R2 (30 days, or longer if you raised retention). A restore uses the passphrase that created that file |
| `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` | Cloudflare R2 API token | Create a new token scoped to the backup bucket, update `.env`, run `systemctl start studyguide-backup.service`, delete the old token |
| `DEPLOY_SSH_KEY` | GitHub Actions secret, `authorized_keys` | Add the new public key, update `DEPLOY_SSH_KEY`, run a deploy, remove the old public key |
| GitHub `GITHUB_TOKEN` | Actions, for that job only | Nothing to rotate. It expires with the workflow run |

`DB_PASSWORD` and the backup passphrase are the ones that strand you if you lose the password manager copy. Store them there before the first real deploy.

## 10. Logs and metrics

App logs are ECS JSON on the container stdout (`LOG_FORMAT=json`):

```bash
docker compose -f compose.prod.yaml logs -f --tail=100 app
```

Prometheus and the health probes are on the host loopback. They are not in the Caddy site. From your laptop:

```bash
ssh -L 8081:127.0.0.1:8081 deploy@<server>
curl -fsS http://127.0.0.1:8081/actuator/health
curl -fsS http://127.0.0.1:8081/actuator/health/liveness
curl -fsS http://127.0.0.1:8081/actuator/health/readiness
curl -fsS http://127.0.0.1:8081/actuator/prometheus
curl -fsS http://127.0.0.1:8081/actuator/info
```

Readiness includes the database. Liveness is only the process lifecycle, so a Postgres blip does not by itself fail the liveness probe. UFW does not allow 8081 from the network. Do not add that rule.

## 11. LLM kill switch

Set `LLM_ENABLED=false` in `.env` and recreate the app:

```bash
cd /opt/ai-study-guide
# edit .env
docker compose -f compose.prod.yaml up -d app
```

Calls that would reach OpenAI return 503 `LLM_DISABLED`. Uploads of pasted text and digital PDFs still extract. OCR, study generation, grading, ask, and embeddings stop. Set it back to `true` and recreate the app to turn them on. The compose file does not override `LLM_ENABLED`.

## Files

| Path | Role |
|---|---|
| `Dockerfile`, `.dockerignore` | Layered JDK 21 image, user `10001`, `curl` for the container probe |
| `compose.prod.yaml` | Postgres, app, Caddy |
| `deploy/Caddyfile` | HTTPS, 600 MB body, unbuffered reverse proxy |
| `deploy/.env.prod.example` | Dummy production variables |
| `.github/workflows/build.yml` | `docker build` on every PR, no push |
| `.github/workflows/deploy.yml` | Manual build, GHCR push, SSH deploy |
| `deploy/backup.sh`, `deploy/restore.sh` | Encrypted dump and restore |
| `deploy/systemd/` | Nightly timer at 03:15 |
| `deploy/server-setup.sh` | Ubuntu 24.04 hardening |
| `deploy/smoke.sh` | End-to-end check |
