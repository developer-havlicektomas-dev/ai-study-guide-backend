# AI Study Guide — backend

Kotlin / Spring Boot 4.1.2 / JDK 21 / Spring AI 2.1.0 (OpenAI **Responses API**, `OpenAiResponsesChatModel`) /
Postgres 17 + pgvector / Flyway. Modular monolith under `dev.havlicek.studyguide` (`api`, `auth`, `intake`,
`ingestion`, `study`, `grading`, `retrieval`, `jobs`, `llm`, `billing`, `usage`, `privacy`).

**Phase 1** (this commit): skeleton, RFC 9457 ProblemDetail errors, hashed API keys, `GET /actuator/health`,
`GET /api/v1/me`, secret hygiene (gitleaks + config test), CI, and a live LLM smoke test on `gpt-6.1-terra` and
`gpt-6-luna`.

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
```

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
| `SPRING_DOCKER_COMPOSE_ENABLED` | bootRun | `false` when you run your own Postgres |
| `FIREBASE_PROJECT_ID`, `REVENUECAT_WEBHOOK_AUTH`, `REVENUECAT_API_KEY` | later phases | not used yet |

## API (Phase 1)

| Method & path | Auth | |
|---|---|---|
| `GET /actuator/health` | public | `{"status":"UP"}` |
| `GET /api/v1/me` | `X-API-Key` | profile of the key's user |

Errors are RFC 9457 `application/problem+json` with a stable `code` member, e.g.

```json
{"type":"urn:studyguide:error:unauthenticated","title":"Missing or invalid credentials","status":401,
 "detail":"Send your API key in the X-API-Key header","instance":"/api/v1/me","code":"UNAUTHENTICATED"}
```

API keys are random 256-bit tokens; the database stores only their SHA-256 (`api_key.key_hash`) and the check uses a
constant-time comparison. They are for dev/CI; mobile clients will use Firebase ID tokens (Phase 10).
