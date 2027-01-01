# AI Study Guide — backend

Kotlin / Spring Boot 4.1.2 / JDK 21 / Spring AI 2.1.0 (OpenAI **Responses API**, `OpenAiResponsesChatModel`) /
Postgres 17 + pgvector / Flyway. Modular monolith under `dev.havlicek.studyguide` (`api`, `auth`, `intake`,
`ingestion`, `study`, `grading`, `retrieval`, `jobs`, `llm`, `billing`, `usage`, `privacy`).

**Phase 1**: skeleton, RFC 9457 ProblemDetail errors, hashed API keys, `GET /actuator/health`,
`GET /api/v1/me`, secret hygiene (gitleaks + config test), CI, and a live LLM smoke test on `gpt-6.1-terra` and
`gpt-6-luna`.

**Phase 2**: one LLM gateway. Every chat, structured and streaming call picks a model from the job × plan table,
checks the kill switch and the spend caps, and writes one `llm_usage` row (including failures, as zeros).

**Phase 3**: background jobs. Workers claim with `SELECT … FOR UPDATE SKIP LOCKED`, retry with jittered backoff,
cancel cooperatively, run `onFinally` once at a terminal state, and stream progress over SSE.

## ⚠️ Never commit secrets

This repository is **public**. Keys, tokens, passwords and service-account files never go into git — not in code,
not in `application*.yml`, not in tests, not in history.

- Configuration only uses `${ENV}` placeholders; secrets have no defaults. `ConfigSecretsTest` fails the build if an
  `application*.yml` contains anything key-like.
- Real values live in your **git-ignored** `.env` (copy `.env.example`, which holds dummy values only).
- `./gradlew build` runs `secretScan` (gitleaks over the working tree) as part of `check`; it is skipped with a
  warning if gitleaks isn't installed. CI runs gitleaks over the full history on every push and PR.
- Install the pre-commit hook once per clone: `scripts/install-hooks.sh` (gitleaks on staged files).
- If a secret ever gets committed: **rotate it first**, then clean history. Removing the file is not enough.

### GitHub secret scanning + push protection

Repo → **Settings → Code security** (public repos get these for free):
1. **Secret Protection / Secret scanning** → Enable.
2. **Push protection** → Enable (blocks pushes that contain recognised secrets).
3. Optionally enable **Dependabot alerts**.

## Run locally

Requirements: JDK 21, Postgres 17 with the pgvector extension (or Docker for `compose.yaml`), optionally
[gitleaks](https://github.com/gitleaks/gitleaks#installing).

```bash
cp .env.example .env            # then edit: DB_PASSWORD, DEV_API_KEY (scripts/new-api-key.sh), OPENAI_API_KEY
set -a; . ./.env; set +a

# A) with Docker: bootRun starts compose.yaml (pgvector/pgvector:pg17)
./gradlew bootRun

# B) without Docker: your own Postgres 17 + pgvector
#    CREATE ROLE ai_study_guide LOGIN PASSWORD '...';
#    CREATE DATABASE ai_study_guide OWNER ai_study_guide;  CREATE DATABASE ai_study_guide_test OWNER ai_study_guide;
#    in both DBs, as superuser: CREATE EXTENSION vector;
SPRING_DOCKER_COMPOSE_ENABLED=false ./gradlew bootRun

curl -s localhost:8080/actuator/health                          # {"status":"UP"}
curl -s localhost:8080/api/v1/me                                # 401 application/problem+json
curl -s -H "X-API-Key: $DEV_API_KEY" localhost:8080/api/v1/me   # 200, the dev user
```

## Tests

```bash
./gradlew build      # unit + integration tests against Postgres DB ai_study_guide_test, secretScan; no OpenAI calls
./gradlew liveTest   # @Tag("live") tests against OpenAI; runs only if OPENAI_API_KEY is set (costs < $0.01)
./gradlew devSpend   # prints DEV+EVAL spend vs the $10 budget (refuse at $8); needs DB_URL, DB_USERNAME, DB_PASSWORD
```

`live` and `eval` tests abort before calling OpenAI when the dev/eval budget guard says stop (DEV+EVAL spend has
reached `LLM_DEV_REFUSE_AT_USD`).

Integration tests use a real Postgres (no Testcontainers): `TEST_DB_URL` (default
`jdbc:postgresql://localhost:5432/ai_study_guide_test`), `DB_USERNAME`, `DB_PASSWORD`. CI uses a
`pgvector/pgvector:pg17` service container. `-PskipLive` forces `liveTest` off.

## Environment variables

| Variable | Needed for | Notes |
|---|---|---|
| `DB_URL` | app | default `jdbc:postgresql://localhost:5432/ai_study_guide` |
| `DB_USERNAME` | app, tests | default `ai_study_guide` |
| `DB_PASSWORD` | app, tests | **secret**, no default |
| `TEST_DB_URL` | tests | default `jdbc:postgresql://localhost:5432/ai_study_guide_test` |
| `OPENAI_API_KEY` | LLM calls, `liveTest` | **secret**, no default |
| `DEV_API_KEY` | optional dev/CI user | **secret**, ≥ 32 chars; only its SHA-256 is stored |
| `LLM_ENABLED` | kill switch | default `true`; `false` → 503 `LLM_DISABLED` |
| `LLM_ENVIRONMENT` | ledger `environment` | `DEV` (default), `EVAL` or `PROD`. DEV and EVAL share the dev budget |
| `LLM_SAFETY_IDENTIFIER_SALT` | Responses `safety_identifier` | optional; SHA-256 of `salt + userId` |
| `LLM_GLOBAL_DAILY_USD` | all users, UTC day | default `5` |
| `LLM_MONTHLY_CAP_FREE_USD` | per FREE user, UTC month | default `0.30` |
| `LLM_MONTHLY_CAP_PRO_USD` | per PRO user, UTC month | default `5` |
| `LLM_DEV_BUDGET_USD` | `devSpend` ceiling | default `10` |
| `LLM_DEV_REFUSE_AT_USD` | dev/eval guard | default `8` (refuse when DEV+EVAL spend reaches this) |
| `LLM_LONG_CONTEXT_PRICE_FACTOR` | prompts over 272,000 input tokens | default `1.0` — verify on the OpenAI pricing page |
| `DEV_LLM_PING_ENABLED` | `POST /api/v1/dev/llm/ping` | default `false` |
| `DEV_PLAN_OVERRIDE_ENABLED` | `X-Plan: PRO` | default `false`; everyone is FREE until Phase 11 |
| `DEV_DUMMY_JOBS_ENABLED` | `POST /api/v1/dev/jobs/dummy` | default `false`. The dummy handler makes no LLM calls |
| `JOBS_WORKER_COUNT` | job runner | default `2`. `0` claims nothing |
| `JOBS_POLL_INTERVAL` | claim loop | default `500ms` |
| `JOBS_LOCK_TIMEOUT` | stuck RUNNING rows | default `10m`. Re-queued, or FAILED when attempts are used up |
| `JOBS_RETRY_BASE`, `JOBS_RETRY_CAP` | retry backoff | default `1s` / `60s`. Equal jitter, see below |
| `JOBS_HEARTBEAT_INTERVAL` | SSE comment | default `15s` |
| `JOBS_EVENT_POLL_INTERVAL` | SSE poll of `job_event` | default `250ms` |
| `JOBS_MAX_ATTEMPTS` | new jobs | default `3` |
| `JOBS_SHUTDOWN_WAIT` | runner stop | default `20s`. In-flight work is re-queued and the attempt is given back |
| `SPRING_DOCKER_COMPOSE_ENABLED` | bootRun | `false` when you run your own Postgres |
| `FIREBASE_PROJECT_ID`, `REVENUECAT_WEBHOOK_AUTH`, `REVENUECAT_API_KEY` | later phases | not used yet |

## LLM gateway (Phase 2)

`LlmGateway` is the only entry point for chat, structured and streaming calls. Before each call it checks, in order:
kill switch (`LLM_ENABLED=false` → 503 `LLM_DISABLED`) → global UTC-day cap (429 `GLOBAL_DAILY_CAP_REACHED`) →
the caller's UTC-month cap (429 `MONTHLY_CAP_REACHED`) → dev/eval budget on DEV and EVAL processes
(503 `DEV_BUDGET_REACHED` when all-time DEV+EVAL spend reaches the refuse-at amount). A provider timeout is
504 `LLM_TIMEOUT`; upstream 5xx, rate limits and connection failures are 503 (`LLM_UNAVAILABLE` or
`LLM_RATE_LIMITED`). Prompts and note text are never logged or copied into errors.

Spring AI's Responses model always sends `store: false` (the option is not configurable). Every Responses call also
sends `safetyIdentifier` = SHA-256 hex of `LLM_SAFETY_IDENTIFIER_SALT + userId`.

### Profiles (`studyguide.llm.profiles.<JOB>.<PLAN>`)

| Job | Effort | Max output tokens | Timeout | FREE model | PRO model |
|---|---|---|---|---|---|
| OCR | none | 4096 | 120s | gpt-6-luna | gpt-6.1-terra |
| GENERATE | low | 8192 | 180s | gpt-6-luna | gpt-6.1-terra |
| GRADE | none | 2048 | 60s | gpt-6-luna | gpt-6.1-terra |
| ASK | low | 2048 | 90s | gpt-6-luna | gpt-6.1-terra |
| EMBED | — | — | 30s | text-embedding-3-small | text-embedding-3-small |

Override any single field in config. Embeddings are priced and routed here; the embedding model stays off until Phase 9.

### Prices (USD per 1M tokens)

| Model | Input | Cached input | Output |
|---|---|---|---|
| gpt-6.1-terra | 1.00 | 0.05 | 5.00 |
| gpt-6-luna | 0.10 | 0.01 | 0.50 |
| text-embedding-3-small | 0.02 | 0 | 0 |

`cost = ((input − cached) × input + cached × cached + output × output) / 1_000_000`. Reasoning tokens are already
part of output and are stored beside it, not added again. Prompts **above 272,000 input tokens** are multiplied by
`studyguide.llm.long-context-price-factor` (default `1.0`; verify on the OpenAI pricing page). The threshold is
`studyguide.llm.long-context-input-limit` (default 272000). Stored as
`numeric(12,6)`.

### Caps

| Key | Default | Refusal |
|---|---|---|
| `studyguide.llm.enabled` | true | 503 `LLM_DISABLED` |
| `studyguide.llm.caps.global-daily-usd` | 5 | 429 `GLOBAL_DAILY_CAP_REACHED` |
| `studyguide.llm.caps.free-monthly-usd` | 0.30 | 429 `MONTHLY_CAP_REACHED` |
| `studyguide.llm.caps.pro-monthly-usd` | 5 | 429 `MONTHLY_CAP_REACHED` |
| `studyguide.llm.caps.dev-budget-usd` | 10 | reported by `devSpend` |
| `studyguide.llm.caps.dev-refuse-at-usd` | 8 | 503 `DEV_BUDGET_REACHED` |

```bash
# with DEV_LLM_PING_ENABLED=true
curl -s -X POST -H "X-API-Key: $DEV_API_KEY" -H 'Content-Type: application/json' \
  -d '{"job":"GRADE"}' localhost:8080/api/v1/dev/llm/ping
curl -s -H "X-API-Key: $DEV_API_KEY" localhost:8080/api/v1/usage
./gradlew devSpend
```

## Jobs (Phase 3)

Long work runs on a worker, not on the request thread. `POST /api/v1/dev/jobs/dummy` (only when
`DEV_DUMMY_JOBS_ENABLED=true`) enqueues a fake job that reports `step 1/N` … `step N/N` and does not call a model.
The same `Idempotency-Key` for the same user returns the original job instead of starting another one.

Progress is stored twice: the latest numbers on `job`, and every change as a `job_event` row (`seq` 1, 2, 3, …).
`GET /jobs/{id}/events` is `text/event-stream`. It polls `job_event` (no `LISTEN/NOTIFY`), sends `id: <seq>` so
`Last-Event-ID` resumes after a disconnect, writes a `: heartbeat` comment every `JOBS_HEARTBEAT_INTERVAL`, and
closes after `succeeded`, `failed` or `cancelled`.

Workers claim with `UPDATE job SET status = 'RUNNING' … WHERE id = (SELECT id … FOR UPDATE SKIP LOCKED LIMIT 1)`,
then run the handler **outside** that transaction. A failed attempt waits
`min(cap, base * 2^(attempt-1)) * (0.5 + 0.5 * random)` and is tried again until `max_attempts`. A queued cancel
flips the row to `CANCELLED` immediately. A running cancel sets `cancel_requested_at`; the handler's next
`progress` or `isCancelled` throws and the job ends as `CANCELLED`. `onFinally` hooks run once per terminal job
(`finally_ran_at`). A lock older than `JOBS_LOCK_TIMEOUT` is re-queued, or marked `FAILED` when no attempts remain.
`progress` refreshes `locked_at`, so a live handler is not treated as stuck.

```bash
# DEV_DUMMY_JOBS_ENABLED=true
JOB=$(curl -s -X POST -H "X-API-Key: $DEV_API_KEY" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: dummy-demo-1' \
  -d '{"steps":5,"stepMillis":400}' \
  localhost:8080/api/v1/dev/jobs/dummy)
# HTTP 202 {"jobId":"..."}
JOB_ID=$(printf '%s' "$JOB" | sed -n 's/.*"jobId":"\([^"]*\)".*/\1/p')

curl -s -H "X-API-Key: $DEV_API_KEY" "localhost:8080/api/v1/jobs/$JOB_ID"

# -N flushes each event. Replay is ordered; the stream ends on the terminal event.
curl -N -H "X-API-Key: $DEV_API_KEY" -H 'Accept: text/event-stream' \
  "localhost:8080/api/v1/jobs/$JOB_ID/events"

curl -s -X POST -H "X-API-Key: $DEV_API_KEY" "localhost:8080/api/v1/jobs/$JOB_ID/cancel"
```

Start the events `curl` in another terminal before the dummy finishes if you want to watch it move. A client that
connects afterwards still receives the full log, then the stream closes. Repeating the POST with the same
`Idempotency-Key` returns the same `jobId`. Another user's id is a 404. Cancelling a finished job is a 409.

## API (Phase 1, 2 and 3)

| Method & path | Auth | |
|---|---|---|
| `GET /actuator/health` | public | `{"status":"UP"}` |
| `GET /api/v1/me` | `X-API-Key` | profile of the key's user |
| `GET /api/v1/usage` | `X-API-Key` | UTC month-to-date and today: calls, tokens, cost, plus plan and monthly cap |
| `POST /api/v1/dev/llm/ping` | `X-API-Key` | only when `DEV_LLM_PING_ENABLED=true`. One short GRADE (or `{"job":"ASK"}`) call through the gateway |
| `POST /api/v1/dev/jobs/dummy` | `X-API-Key` | only when `DEV_DUMMY_JOBS_ENABLED=true`. 202 `{"jobId"}`. Optional `Idempotency-Key`. Body `{steps, stepMillis, failTimes?}` |
| `GET /api/v1/jobs/{id}` | `X-API-Key` | status, progress, message, result, error, attempts. Another user's job is 404 |
| `GET /api/v1/jobs/{id}/events` | `X-API-Key` | `text/event-stream`. `Last-Event-ID` resumes. Ends on succeeded / failed / cancelled |
| `POST /api/v1/jobs/{id}/cancel` | `X-API-Key` | queued → cancelled now; running → cooperative cancel. 409 if already terminal |

Errors are RFC 9457 `application/problem+json` with a stable `code` member, e.g.

```json
{"type":"urn:studyguide:error:unauthenticated","title":"Missing or invalid credentials","status":401,
 "detail":"Send your API key in the X-API-Key header","instance":"/api/v1/me","code":"UNAUTHENTICATED"}
```

API keys are random 256-bit tokens; the database stores only their SHA-256 (`api_key.key_hash`) and the check uses a
constant-time comparison. They are for dev/CI; mobile clients will use Firebase ID tokens (Phase 10).
