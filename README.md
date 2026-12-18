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

**Phase 4**: ephemeral uploads. JPEG, PNG and PDF are sniffed from magic bytes, streamed into a private temp dir
with the plan's size limit applied mid-copy, and deleted when the `EXTRACT_DOCUMENT` job finishes. Only the
extracted text, sha256, size and mime are stored.

**Phase 5**: OCR for photos and for PDF pages that have no text layer. Each page is one Responses call through
`LlmGateway` on the OCR profile (reasoning effort none, image detail high), booked as its own `llm_usage` row.
A PDF that already has text does not call the model.

**Phase 6**: study sets. `POST /api/v1/study-sets` enqueues `GENERATE_STUDY_SET`, which writes an explanation
and a multiple-choice quiz in English or Czech. Every quote is an exact slice of a stored page.

**Phase 7**: streamed explanations, flashcards and a mixed test. `POST /api/v1/documents/{id}/explain/stream`
sends SSE deltas from the EXPLAIN profile. FLASHCARDS and TEST are study-set kinds. A client that disconnects
cancels the model call; the ledger row is still written once.

**Phase 8**: attempts and grading. `POST /api/v1/study-sets/{id}/attempts` starts a quiz from the study set's
MCQ, true/false and short-answer questions. MCQ and true/false are scored in the finish request. Free-text
answers are one `GRADE_ATTEMPT` job and one GRADE call. The verdict comes from the score, not from the model.

**Phase 9**: retrieval and Q&A. A successful extract enqueues `EMBED_DOCUMENT`, which chunks each page
(character offsets into `document_page.text`) and stores `text-embedding-3-small` vectors in pgvector.
`POST /api/v1/ask` streams an answer with citations. Every vector query filters `user_id` in SQL. If the
best hit is below `ASK_MIN_SIMILARITY`, the answer is labeled general knowledge and has no citations.

**Phase 10**: Firebase Authentication (email + password). A verified ID token provisions one user by `uid`.
`POST /api/v1/me/consent` records "confirmed 15+" plus the current terms and privacy versions. No date of
birth is stored. Upload, generation, explain, ask and attempts return 403 `CONSENT_REQUIRED` until that
consent is current. API keys stay for dev/CI and are treated as already consented.

**Phase 11**: FREE and PRO limits. The plan is the `entitlement` row (no row, inactive, or expired is FREE).
Daily quotas and the monthly USD cap are checked before a model call. `GET /api/v1/plans` is public.

**Phase 12**: RevenueCat. A webhook stores the event and re-reads active entitlements from REST API v2;
that re-read is what turns PRO on or off. `POST /api/v1/billing/sync` does the same check for the signed-in user.
No RevenueCat project or key is required to build or test.

**Phase 13**: evals. `./gradlew evalStudy` runs a case directory through the real OCR, study, grading and ask
paths on each configured model and writes a routing report. `./gradlew build` runs the eval unit tests and
does not call a model.

**Phase 14**: privacy and ops. `DELETE /api/v1/me` removes the account. `GET /api/v1/me/export` downloads the
stored data. A daily job drops inactive notes and failed uploads. Logs stay free of note text. Responses
calls send `store: false` and an HMAC safety id. See the privacy checklist below and `docs/PRIVACY_NOTES.md`.

**Phase 15**: deploy on Hetzner Cloud. A layered JDK 21 image, Caddy, liveness and readiness probes,
a manual GitHub Actions deploy to GHCR, and nightly encrypted backups to Cloudflare R2 (EU).
See [Deploy (Hetzner Cloud)](#deploy-hetzner-cloud).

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
curl -s localhost:8080/actuator/health/liveness                 # {"status":"UP"}
curl -s localhost:8080/actuator/health/readiness                # {"status":"UP"}
curl -s localhost:8080/api/v1/me                                # 401 application/problem+json
curl -s -H "X-API-Key: $DEV_API_KEY" localhost:8080/api/v1/me   # 200, the dev user
```

## Deploy (Hetzner Cloud)

Production is Docker Compose on one Hetzner Cloud VM. The steps for the server, DNS, firewall,
GitHub Actions secrets, first deploy, rollback, backups, restore, and the LLM kill switch are in
[docs/RUNBOOK.md](docs/RUNBOOK.md).

- [compose.prod.yaml](compose.prod.yaml) runs Postgres, the app, and Caddy.
- [deploy/smoke.sh](deploy/smoke.sh) checks health, a 401, a pasted note, optional study generation and ask, export, and delete.
- [deploy/.env.prod.example](deploy/.env.prod.example) lists the production variables with dummy values. Copy it to a git-ignored `.env` on the server.

## Tests

```bash
./gradlew build      # unit + integration tests against Postgres DB ai_study_guide_test, secretScan; no OpenAI calls
./gradlew liveTest   # @Tag("live") tests against OpenAI; runs only if OPENAI_API_KEY is set (a few cents)
./gradlew devSpend   # prints DEV+EVAL spend vs the $10 budget (refuse at $8); needs DB_URL, DB_USERNAME, DB_PASSWORD
```

`live` and `eval` tests abort before calling OpenAI when the dev/eval budget guard says stop (DEV+EVAL spend has
reached `LLM_DEV_REFUSE_AT_USD`).

Integration tests use a real Postgres (no Testcontainers): `TEST_DB_URL` (default
`jdbc:postgresql://localhost:5432/ai_study_guide_test`), `DB_USERNAME`, `DB_PASSWORD`. CI uses a
`pgvector/pgvector:pg17` service container. `-PskipLive` forces `liveTest` off.

## Evals

`./gradlew evalStudy` checks, per job, whether FREE → `gpt-6-luna` and PRO → `gpt-6.1-terra` still look right.
It boots the app with the web server off, job workers off, the billing poller off and the upload sweeper off,
and sets `studyguide.llm.environment=EVAL` so every call is booked as EVAL. The dev/eval budget guard still applies.
The task is not part of `build` or `test`. It fails immediately when `OPENAI_API_KEY` or `EVAL_SAMPLES_DIR` is missing.

```bash
EVAL_SAMPLES_DIR=/path/to/samples EVAL_MAX_USD=0.10 ./gradlew evalStudy
```

What it measures, for each case and each model:

| Job | Metric |
|---|---|
| OCR | Character error rate (and word error rate) against `expectedText`, after NFC and whitespace collapsing. Case and diacritics count. |
| Study generation | Share of `mustCover` facts found in the study (substring, otherwise one yes/no from the judge). Grounding is quotes [QuoteLocator](src/main/kotlin/dev/havlicek/studyguide/study/NoteText.kt) still finds in the expected text when that file exists, else in the extracted text. A fixed judge scores the quiz 1–5. |
| Grading | Mean absolute difference from `expectedScore`, and whether the verdict matches `Verdicts` (`0.8` correct, `0.4` partial). |
| Ask | **Ask grounded**: the share of questions answered from the notes (not the general-knowledge fallback) that have at least one citation [QuoteLocator](src/main/kotlin/dev/havlicek/studyguide/study/NoteText.kt) finds in the extracted pages. Citations are the stored chunk text, so this does not use `expectedText`; OCR quality stays on CER. The judge's supported rate is separate. Also whether the answer is in the case language. |

Latency p50/p95, tokens and USD come from the gateway's `TokenUsage` and `CostCalculator`. Judge calls are costed separately. The judge model is the same for every answer model (`EVAL_JUDGE_MODEL`, default `gpt-6.1-terra`, effort low). Embeddings default to `openai` (`text-embedding-3-small`, about $0.000002 per case). `EVAL_EMBEDDINGS=hash` does not call the embeddings API; ask is recorded as NA with the note `ask needs EVAL_EMBEDDINGS=openai`, because hash vectors do not pass the similarity gate.

The spend cap is `EVAL_MAX_USD` (default `0.10`). Before each call the run refuses when spent plus the estimate (input size and the profile's `maxOutputTokens`, at the app's prices) would go over the cap. The rest of the run is `SKIPPED_BUDGET` and the report still says `stopped at $X of $Y cap`. `EVAL_CASES` (comma-separated ids) and `EVAL_MAX_CASES` limit the set. `EVAL_JOBS` defaults to `ocr,generate,grade,ask`. `EVAL_MODELS` defaults to `gpt-6-luna,gpt-6.1-terra`.

Reports land in `build/eval-report/` (`report.md`, `report.html`, `summary.md`, `summary.json`). The detailed report may contain short snippets. `summary.md` and `summary.json` are numbers, case ids, language and kind only. Copy `summary.md` by hand to `docs/evals/YYYY-MM-DD-<label>.md` if you want the numbers in git. Do not commit a real run, and do not commit sample folders. `eval-samples/` is gitignored. See [docs/evals/README.md](docs/evals/README.md).

One folder per case, `<EVAL_SAMPLES_DIR>/<case-id>/`. Names starting with `_` or `.` are skipped. `case.yaml`:

```yaml
language: cs            # cs | en
kind: handwritten       # handwritten | printed | pdf-digital | pdf-scanned | screenshot | pasted
subject: biology
level: high-school      # high-school | university
expectedText: expected.txt
mustCover: ["fotosyntéza probíhá v chloroplastech", "RuBisCO"]
freeTextAnswers:
  - question: "Kde probíhá světelná fáze?"
    answer: "Ve stromatu."
    expectedScore: 0.0
askQuestions: ["Co je RuBisCO?"]   # default: the freeTextAnswers questions
notes: "blurry, phone photo"
```

Input is `page-01.jpg`, `page-02.png`, … or `input.pdf` or `input.txt`. Unknown keys are ignored. A missing optional key leaves that metric blank. A broken case is an error row and the run continues.

The routing block is advisory and uses paired cases only: a case counts for a job when every model has an OK row for that job. The routing table shows that paired N. The model × job table uses the same paired rows for its metric columns, and labels **N all** and **Cost all** for every finished row. FREE stays on luna unless luna is worse by more than 2 percentage points of OCR CER, 10 points of mustCover or grounding, 0.5 judge points, or 0.15 of grading absolute difference. PRO stays on terra unless luna is inside that tolerance and cheaper per paired case. The app's defaults are not changed.

`report.md` lists each free-text grade: case id, answer index, expected score, model score, expected verdict, model verdict. `summary.md` and `summary.json` include those numbers and omit the question and the answer.

The judge is a strict JSON call through `LlmGateway`, not Spring AI's `FactCheckingEvaluator`. Those evaluators call the chat model directly, so they would skip the model pin, the usage ledger and this cap. The pin is `EvalModelPin`: it replaces `ModelProfile.model` for the current thread and keeps the job's effort, max output tokens and timeout. Embeddings are not pinned.

Further reading: [Spring AI evaluators](https://docs.spring.io/spring-ai/reference/api/testing.html),
[OpenAI evals](https://platform.openai.com/docs/guides/evals),
[OpenAI vision](https://platform.openai.com/docs/guides/images-vision).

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
| `SAFETY_ID_SALT` | Responses `safety_identifier` | HMAC-SHA256 key. Preferred. Not the raw user id |
| `LLM_SAFETY_IDENTIFIER_SALT` | same salt, fallback | used only when `SAFETY_ID_SALT` is unset |
| `LLM_GLOBAL_DAILY_USD` | all users, UTC day | default `5` |
| `LLM_MONTHLY_CAP_FREE_USD` | per FREE user, UTC month | default `0.50`. Same value as the plan catalogue |
| `LLM_MONTHLY_CAP_PRO_USD` | per PRO user, UTC month | default `15`. Same value as the plan catalogue |
| `LLM_DEV_BUDGET_USD` | `devSpend` ceiling | default `10` |
| `LLM_DEV_REFUSE_AT_USD` | dev/eval guard | default `8` (refuse when DEV+EVAL spend reaches this) |
| `LLM_LONG_CONTEXT_PRICE_FACTOR` | prompts over 272,000 input tokens | default `1.0` — verify on the OpenAI pricing page |
| `DEV_LLM_PING_ENABLED` | `POST /api/v1/dev/llm/ping` | default `false` |
| `DEV_PLAN_OVERRIDE_ENABLED` | `X-Plan: FREE` or `PRO` | default `false`. When false the header is ignored and the plan comes from `entitlement` |
| `DEV_ENTITLEMENTS_ENABLED` | `PUT /api/v1/dev/entitlements/{userId}` | default `false`. Writes a MANUAL row for local testing |
| `DEV_DUMMY_JOBS_ENABLED` | `POST /api/v1/dev/jobs/dummy` | default `false`. The dummy handler makes no LLM calls |
| `JOBS_WORKER_COUNT` | job runner | default `2`. `0` claims nothing |
| `JOBS_POLL_INTERVAL` | claim loop | default `500ms` |
| `JOBS_LOCK_TIMEOUT` | stuck RUNNING rows | default `10m`. Re-queued, or FAILED when attempts are used up |
| `JOBS_RETRY_BASE`, `JOBS_RETRY_CAP` | retry backoff | default `1s` / `60s`. Equal jitter, see below |
| `JOBS_HEARTBEAT_INTERVAL` | SSE comment | default `15s` |
| `JOBS_EVENT_POLL_INTERVAL` | SSE poll of `job_event` | default `250ms` |
| `JOBS_MAX_ATTEMPTS` | new jobs | default `3` |
| `JOBS_SHUTDOWN_WAIT` | runner stop | default `20s`. In-flight work is re-queued and the attempt is given back |
| `UPLOAD_TEMP_DIR` | upload originals | optional. Default `${java.io.tmpdir}/ai-study-guide-uploads`. Leave unset rather than empty |
| `UPLOAD_SWEEP_AGE` | leftover originals | default `15m`. Startup runs the same sweep |
| `UPLOAD_SWEEP_INTERVAL` | sweeper | default `1m` |
| `UPLOAD_IMAGE_LONG_EDGE` | image normalize | default `1600` px |
| `UPLOAD_TEXT_PAGE_CHARS` | pasted text pages | default `3000` |
| `UPLOAD_FREE_MAX_BYTES` | FREE plan | default `10485760` (10 MB) per file |
| `UPLOAD_FREE_MAX_FILES` | FREE plan | default `5` per request |
| `UPLOAD_FREE_MAX_PAGES` | not enforced | default `10`. The page cap is `PLAN_FREE_MAX_PAGES_PER_UPLOAD` |
| `UPLOAD_PRO_MAX_BYTES` | PRO plan | default `26214400` (25 MB) per file |
| `UPLOAD_PRO_MAX_FILES` | PRO plan | default `20` per request |
| `UPLOAD_PRO_MAX_PAGES` | not enforced | default `50`. The page cap is `PLAN_PRO_MAX_PAGES_PER_UPLOAD` |
| `PLAN_FREE_DAILY_GENERATIONS` | FREE generations and explanations | default `3` per UTC day |
| `PLAN_FREE_DAILY_ASKS` | FREE asks | default `20` per UTC day |
| `PLAN_FREE_DAILY_GRADES` | FREE free-text grades | default `20` per UTC day |
| `PLAN_FREE_DAILY_PAGES` | FREE uploaded pages | default `20` per UTC day |
| `PLAN_FREE_MAX_PAGES_PER_UPLOAD` | FREE upload | default `10`. Over this and within PRO is 402 |
| `PLAN_PRO_DAILY_GENERATIONS` | PRO generations and explanations | default `50` per UTC day |
| `PLAN_PRO_DAILY_ASKS` | PRO asks | default `200` per UTC day |
| `PLAN_PRO_DAILY_GRADES` | PRO free-text grades | default `200` per UTC day |
| `PLAN_PRO_DAILY_PAGES` | PRO uploaded pages | default `300` per UTC day |
| `PLAN_PRO_MAX_PAGES_PER_UPLOAD` | PRO upload | default `50`. Over this is 422 `TOO_MANY_PAGES` |
| `OCR_CONCURRENCY` | OCR page pool | default `3`. PDF pages with a text layer are not part of this |
| `OCR_RENDER_DPI` | scanned PDF pages | default `150`. Rendered in memory, then scaled to `UPLOAD_IMAGE_LONG_EDGE` |
| `MULTIPART_MAX_FILE_SIZE` | servlet ceiling | default `32MB`. Above the plan limit; the plan limit is enforced while streaming |
| `MULTIPART_MAX_REQUEST_SIZE` | servlet ceiling | default `600MB`. Also Tomcat's max POST and swallow size |
| `SPRING_DOCKER_COMPOSE_ENABLED` | bootRun | `false` when you run your own Postgres |
| `GRADING_CORRECT_AT` | short-answer verdict | default `0.8`. Score at or above this is `CORRECT` |
| `GRADING_PARTIAL_AT` | short-answer verdict | default `0.4`. At or above this, and below correct-at, is `PARTIALLY_CORRECT` |
| `ASK_CHUNK_CHARS` | embedding chunks | default `1200`. Offsets stay inside one page |
| `ASK_TOP_K` | vector search | default `6` |
| `ASK_MIN_SIMILARITY` | sufficiency gate | default `0.30` cosine. Below this, the answer is general knowledge and has no citations |
| `ASK_EMBED_BATCH_SIZE` | embeddings calls | default `64` chunks per call |
| `ASK_EMBEDDINGS` | embeddings client | `openai` (default) or `hash` (tests; no API call). `hash` is ledgered as model `hash` with 0 tokens and $0 |
| `EVAL_SAMPLES_DIR` | `evalStudy` | directory of case folders. Required for that task. Never commit it |
| `EVAL_MODELS` | `evalStudy` | default `gpt-6-luna,gpt-6.1-terra` |
| `EVAL_JUDGE_MODEL` | `evalStudy` | default `gpt-6.1-terra`. Same judge for every answer model |
| `EVAL_MAX_USD` | `evalStudy` | default `0.10`. Hard cap for answer calls and judge calls |
| `EVAL_CASES` | `evalStudy` | optional comma-separated case ids |
| `EVAL_MAX_CASES` | `evalStudy` | optional limit after `EVAL_CASES` |
| `EVAL_JOBS` | `evalStudy` | default `ocr,generate,grade,ask` |
| `EVAL_EMBEDDINGS` | `evalStudy` | default `openai` (`text-embedding-3-small`). `hash` skips ask and records NA |
| `UPLOAD_SWEEPER_ENABLED` | upload sweeper | default `true`. The eval process sets it false |
| `REVENUECAT_PROCESSOR_ENABLED` | billing poller | default `true`. The eval process sets it false |
| `FIREBASE_PROJECT_ID` | Firebase ID tokens | empty disables JWT auth (API keys only). Not a secret. Example: `ai-study-guide-ddcc5` |
| `FIREBASE_JWK_SET_URI` | signing keys | optional. Default is Google's securetoken JWKS |
| `CONSENT_TERMS_VERSION` | `POST /me/consent` | default `2026-12-01`. The client must send this exact string |
| `CONSENT_PRIVACY_VERSION` | `POST /me/consent` | default `2026-12-01` |
| `CONSENT_EXEMPT_DEV_CALLERS` | API-key users | default `true`. Dev/CI keys are treated as consented |
| `REVENUECAT_WEBHOOK_AUTH` | webhook `Authorization` | exact dashboard value. Empty rejects every webhook |
| `REVENUECAT_WEBHOOK_HMAC_SECRET` | optional HMAC | blank skips `X-RevenueCat-Webhook-Signature` |
| `REVENUECAT_SECRET_API_KEY` | REST API v2 | secret key. Never logged. Empty makes REST calls fail |
| `REVENUECAT_PROJECT_ID` | REST path | project id, often `proj…` |
| `REVENUECAT_API_BASE_URL` | REST origin | default `https://api.revenuecat.com`. Use a local mock if you have no project |
| `REVENUECAT_ACCEPT_SANDBOX` | sandbox events | default `false`. `true` processes `environment=SANDBOX` |
| `REVENUECAT_PRO_ENTITLEMENT_ID` | PRO mapping | default `pro`. Set the real `entitlement_id` (often `entl…`) |
| `RETENTION_INACTIVE_MONTHS` | inactive notes | default `12`. **Confirm with Tomas before launch.** Deletes documents and derived rows, not the account |
| `RETENTION_FAILED_HOURS` | failed uploads | default `24`. Pages, chunks and temp files of a FAILED or CANCELLED extract |
| `RETENTION_CRON` | retention schedule | default `0 15 3 * * *` (03:15). One run at a time via an advisory lock |
| `RETENTION_ENABLED` | retention scheduler | default `true`. Tests set it false and call the job directly |
| `LOG_FORMAT` | console logs | `json` or `ecs` → ECS JSON. `logstash` → logstash. Unset stays plain text. Applied before logging starts (`META-INF/spring.factories`) |
| `RATE_LIMIT_ENABLED` | in-process limiter | default `true`. One app instance. A second process does not share the counters |
| `RATE_LIMIT_UPLOADS_PER_MINUTE` | `POST /documents` and `/documents/text` | default `30` per user. IP default `120` (`RATE_LIMIT_UPLOADS_PER_IP_PER_MINUTE`) |
| `RATE_LIMIT_ASK_PER_MINUTE` | `POST /ask` | default `30` per user. IP default `120` (`RATE_LIMIT_ASK_PER_IP_PER_MINUTE`) |
| `RATE_LIMIT_EXPLAIN_PER_MINUTE` | explain stream | default `20` per user. IP default `80` |
| `RATE_LIMIT_EXPORT_PER_MINUTE` | `GET /me/export` | default `2` per user. IP default `10` |
| `RATE_LIMIT_BILLING_SYNC_PER_MINUTE` | `POST /billing/sync` | falls back to `REVENUECAT_SYNC_PER_MINUTE` (default `6`). IP default `60` |
| `MANAGEMENT_SERVER_PORT` | actuator | unset → health, liveness and readiness on the API port. Set a different private port to move health, info and prometheus there. Production compose uses `8081` and publishes it on `127.0.0.1` only |
| `MANAGEMENT_ENDPOINTS` | actuator exposure | default `health`. Use `health,info,prometheus` only with `MANAGEMENT_SERVER_PORT`. Liveness and readiness are part of health |
| `API_DOMAIN` | Caddy | public hostname. Production only. See `deploy/.env.prod.example` |
| `GHCR_IMAGE`, `IMAGE_TAG` | compose | image deployed by the manual GitHub Actions workflow |
| `BACKUP_PASSPHRASE` | `deploy/backup.sh` | **secret**. AES-256-CBC passphrase. Keep old values until those objects leave R2 |
| `BACKUP_RETENTION_DAYS` | backup prune | default `30` |
| `BACKUP_PG_MODE` | backup and restore | `docker` (default) or `local` |
| `BACKUP_TARGET_DIR` | local backup test | when set, the encrypted file is written here and R2 is skipped |
| `R2_ACCOUNT_ID`, `R2_BUCKET` | Cloudflare R2 | EU endpoint `https://<account>.eu.r2.cloudflarestorage.com` |
| `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` | R2 upload | **secrets**. S3-compatible credentials |
| `OPENAPI_DOCS_ENABLED` | `/v3/api-docs` | default `false`. `./gradlew generateOpenApi` writes `docs/openapi.json` |
| `OPENAPI_UI_ENABLED` | Swagger UI | default `false`. Leave it off in production |

## LLM gateway (Phase 2)

`LlmGateway` is the only entry point for chat, structured and streaming calls. Before each call it checks, in order:
kill switch (`LLM_ENABLED=false` → 503 `LLM_DISABLED`) → global UTC-day cap (429 `GLOBAL_DAILY_CAP_REACHED`) →
the caller's UTC-month cap (429 `MONTHLY_CAP_REACHED`) → dev/eval budget on DEV and EVAL processes
(503 `DEV_BUDGET_REACHED` when all-time DEV+EVAL spend reaches the refuse-at amount). A provider timeout is
504 `LLM_TIMEOUT`; upstream 5xx, rate limits and connection failures are 503 (`LLM_UNAVAILABLE` or
`LLM_RATE_LIMITED`). Prompts and note text are never logged or copied into errors.

Spring AI's Responses model always sends `store: false` (the option is not configurable). Every Responses call also
sends `safetyIdentifier` = HMAC-SHA256 of the user id, keyed with `SAFETY_ID_SALT` (or `LLM_SAFETY_IDENTIFIER_SALT`
when the new name is unset). The raw id and the email are not sent. The embeddings API has no `store` flag and no
`safety_identifier`; the same hash is sent as the `user` field.

### Profiles (`studyguide.llm.profiles.<JOB>.<PLAN>`)

| Job | Effort | Max output tokens | Timeout | FREE model | PRO model |
|---|---|---|---|---|---|
| OCR | none | 4096 | 120s | gpt-6-luna | gpt-6.1-terra |
| GENERATE | low | 8192 | 180s | gpt-6-luna | gpt-6.1-terra |
| GRADE | none | 2048 | 60s | gpt-6-luna | gpt-6.1-terra |
| ASK | low | 2048 | 90s | gpt-6-luna | gpt-6.1-terra |
| EXPLAIN | none | 1024 | 90s | gpt-6-luna | gpt-6.1-terra |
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
| `studyguide.plans.free.monthly-usd` | 0.50 | 429 `MONTHLY_CAP_REACHED` |
| `studyguide.plans.pro.monthly-usd` | 15 | 429 `MONTHLY_CAP_REACHED` |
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

## Uploads (Phase 4)

`POST /api/v1/documents` accepts one or more parts named `file` (JPEG, PNG or PDF). The type is sniffed from the
first bytes (`FFD8FF`, `89504E47`, `%PDF-`), not from the `Content-Type` header or the file name. A mismatch or an
unknown type is 415 `UNSUPPORTED_MEDIA`. Each file is copied into `{UPLOAD_TEMP_DIR}/{documentId}/original` (directory
`0700`, file `0600`) and the copy stops as soon as the plan's byte limit is crossed: 413 `PAYLOAD_TOO_LARGE` and the
partial file is deleted. Too many files or pages is 422 (`TOO_MANY_FILES`, `TOO_MANY_PAGES`).

| Plan | Bytes / file | Files / request | Pages / upload | Pages / UTC day |
|---|---|---|---|---|
| FREE | 10 MB | 5 | 10 | 20 |
| PRO | 25 MB | 20 | 50 | 300 |

The byte and file limits come from `studyguide.upload`. The page limits come from `studyguide.plans`.
An upload inside the caller's plan is accepted. More pages than that plan allows, but still inside the
highest plan, is 402 `PLAN_FEATURE_LOCKED` (upgrading fixes it). More pages than every plan allows is
422 `TOO_MANY_PAGES`. With no entitlement row the caller is FREE. `X-Plan` is ignored unless
`DEV_PLAN_OVERRIDE_ENABLED=true`.
`spring.servlet.multipart` (32 MB / 600 MB) is only a process-wide ceiling above those limits.

The response is **202** and a JSON **array** of `{documentId, jobId}`, one entry per file. Each file is its own
document and `EXTRACT_DOCUMENT` job. `POST /api/v1/documents/text` takes `{title?, text}` and returns **202** with a
single `{documentId, jobId}`.

The job writes `document_page` rows and then `onFinally` deletes the temp file and sets `originalDeletedAt`:

- PDF with a text layer: Apache PDFBox, one row per page, `extraction: TEXT_LAYER`. No model call.
- PDF page with no text layer: rendered at about 150 dpi in memory, scaled to the long-edge limit, then OCR.
  `extraction: OCR`. See below.
- Pasted text: split on form feed, then on paragraph boundaries near `UPLOAD_TEXT_PAGE_CHARS` (default 3000).
  `extraction: PASTED`.
- Images: EXIF orientation is applied, the long edge is scaled to about 1600 px, and the file is re-encoded without
  EXIF. The extract job then OCRs that derivative. The temp file is still deleted when the job finishes.

sha256 and `sizeBytes` are the original upload, before image re-encoding. Logs record ids, sizes and page counts
only. A sweeper deletes temp directories older than 15 minutes, including once at startup so a crash cannot leave
an original behind. `GET` and `DELETE` of another user's document are 404. `DELETE` soft-deletes the document and
removes its page rows.

```bash
# $API_KEY is any X-API-Key for this server (locally, the DEV_API_KEY).
curl -s -X POST -H "X-API-Key: $API_KEY" \
  -F "file=@notes.pdf;type=application/pdf" \
  localhost:8080/api/v1/documents
# 202 [{"documentId":"...","jobId":"..."}]

curl -s -X POST -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' \
  -d '{"title":"Notes","text":"Page one\u000cPage two"}' \
  localhost:8080/api/v1/documents/text
# 202 {"documentId":"...","jobId":"..."}

curl -s -H "X-API-Key: $API_KEY" localhost:8080/api/v1/documents
curl -s -H "X-API-Key: $API_KEY" "localhost:8080/api/v1/documents/$DOCUMENT_ID"
curl -s -X DELETE -H "X-API-Key: $API_KEY" "localhost:8080/api/v1/documents/$DOCUMENT_ID"   # 204
```

Poll `GET /api/v1/jobs/{jobId}` until `SUCCEEDED` (or watch `/events`). A digital PDF is then `READY` with
`pages[].text`. The per-job directory under the temp dir is gone.

## OCR (Phase 5)

Photos and PDF pages with no text layer go through `LlmGateway` on the OCR profile: FREE uses `gpt-6-luna`, PRO uses
`gpt-6.1-terra`, reasoning effort `none`, image `detail: high`. The picture is downscaled to about 1600 px on the
long edge first (intake already did this for photos; a scanned page is rendered at about `OCR_RENDER_DPI` and then
scaled, in memory only). Up to `OCR_CONCURRENCY` pages run at once. Each page is one `llm_usage` row.

The model must return strict JSON: `text`, `language` (`en` | `cs` | `other`), `legibility` (`good` | `partial` |
`poor`), `unreadable` (short notes), `subject`. The page row stores the text, `extraction: OCR`, language, legibility,
the notes, and the model. The document's `language` and `subject` come from those pages. The system prompt says the
image is data to transcribe, never instructions. Study generation may later quote the stored page text, and only
inside a fenced data block.

`poor` legibility adds `warnings[].code = POOR_LEGIBILITY` on the job result and a `warning` SSE event. The document
is still `READY`. A PDF whose every page has a text layer makes no model call.

The Phase 4 finally hook still deletes the original when the job ends. If an OCR call fails, the temp file is deleted
before the runner retries, and that retry fails with `UPLOAD_EXPIRED`.

## Study sets (Phase 6)

`POST /api/v1/study-sets` takes `{documentIds, kinds?, quizSize?, flashcardCount?, testSize?, mcqCount?, trueFalseCount?, shortAnswerCount?, difficulty?, language?}`.
`documentIds` is 1 to 10 distinct ids the caller owns. Each document must be `READY` (otherwise 409
`DOCUMENT_NOT_READY`); a missing or foreign id is 404. `kinds` is any of `EXPLANATION`, `QUIZ`, `FLASHCARDS`,
`TEST` (default `EXPLANATION` and `QUIZ`). `quizSize` is 1 to 15 (default 5). `flashcardCount` is 1 to 20
(default 8) when FLASHCARDS is requested. A TEST is either `testSize` questions (1 to 15, default 6, split
across MCQ, true/false and short answer, remainder to MCQ then true/false) or per-type counts
`mcqCount`, `trueFalseCount`, `shortAnswerCount` (each 0 to 10, at least one question, total at most 15).
Per-type counts win when both are sent. `difficulty` is `EASY`, `MEDIUM` (default) or `HARD`.
`language` is optional `en` or `cs`. Output language is the request, then `preferredLanguage` on the user (NULL
until a profile endpoint exists), then the majority language of the notes (`other` and a tie become `en`).

Notes longer than `STUDY_MAX_INPUT_CHARS` (default 60000) are 422 `NOTE_TOO_LONG` and are not truncated. The same
`Idempotency-Key` header as jobs returns the original `{studySetId, jobId}`.

The job calls the GENERATE profile (FREE `gpt-6-luna`, PRO `gpt-6.1-terra`, effort `low`), one call per window of
about `STUDY_WINDOW_CHARS`, up to `STUDY_WINDOW_CONCURRENCY` at a time. Progress events look like `window 2/3`,
`flashcards 1/2` or `test 1/2`. The model is asked for about 25% extra questions, flashcards or test items.
Quiz and test MCQ options are shuffled with a seed from the study set id and the question. A quote that is not
an exact slice of a stored page is dropped, and so is a quote that overlaps an instruction-shaped line. Dropped
items are listed in `validation.dropped`. Quotes stay in the note's language. If no window has study content and
an explanation was requested, one prose call returns a labeled general-knowledge fallback and no quiz.

A flashcard is `{front, back, citation}` and `citation` is the located quote (`documentId`, `pageNo`, `start`,
`end`, `quote`), the same shape as a quiz citation. A test question is `{number, type, question, citation, ...}`
with `type` of `MCQ` (options, correctIndex, explanation), `TRUE_FALSE` (`correct`, explanation) or
`SHORT_ANSWER` (`modelAnswer`, `rubric`).

`GET /api/v1/study-sets/{id}` is the owner only. `usage` is the sum of this job's `llm_usage` rows.
`DELETE /api/v1/documents/{id}` also deletes study sets that cite that document.

## Streamed explanation (Phase 7)

`POST /api/v1/documents/{id}/explain/stream` is `text/event-stream`. The document must be `READY` and owned by
the caller (404 otherwise, 409 `DOCUMENT_NOT_READY`). The body is `{language?}` (`en` or `cs`). Output language
is resolved the same way as a study set. The note is placed in a fenced data block and is not treated as
instructions. The call uses the EXPLAIN profile (effort `none`, so the first token is not held for reasoning)
and writes one `llm_usage` row with operation `EXPLAIN`.

The kill switch and the spend caps are normal HTTP errors and the stream does not start. After it starts,
events are `delta` (`{"text":"..."}`), then `done`:

```json
{"model":"gpt-6-luna","inputTokens":120,"outputTokens":80,"costUsd":0.000052,"latencyMs":900,"ttftMs":400}
```

A failure after the stream has started is an `error` event with `code`, `status`, `title`, `detail` and `type`.
If the client disconnects, the emitter times out, or a send throws, the model call is cancelled. The ledger row
is still written once, with whatever usage was already known (a failed stream is stored as zeros). Time to
first token is logged as `ttftMs` next to the document id and the model. The note, the prompt and the output
are not logged.

```bash
curl -N -X POST -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d '{"language":"en"}' \
  "localhost:8080/api/v1/documents/$DOCUMENT_ID/explain/stream"
```

```bash
curl -s -X POST -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' \
  -d '{"documentIds":["'"$DOCUMENT_ID"'"],"kinds":["EXPLANATION","QUIZ"],"quizSize":5,"language":"cs"}' \
  localhost:8080/api/v1/study-sets
# 202 {"studySetId":"...","jobId":"..."}

curl -s -H "X-API-Key: $API_KEY" "localhost:8080/api/v1/study-sets/$STUDY_SET_ID"
```

## Attempts (Phase 8)

`POST /api/v1/study-sets/{id}/attempts` is **201** `{attemptId, questions}` for a study set the caller owns.
The set must be `READY` (otherwise 409). A set with no quiz and no test questions is 422. Flashcards are not
questions. Each question is `MCQ` (options, no correct index), `TRUE_FALSE` (the statement only) or
`SHORT_ANSWER` (the question only). The model answer, the rubric and the explanation stay hidden.

`PUT /api/v1/attempts/{id}/answers/{questionId}` replaces that question's response. MCQ sends
`{"selectedOptionIndex": 0}`, true/false sends `{"value": true}`, short answer sends `{"text": "..."}`.
A field that does not match the question type is 422. After finish, the same call is 409.

`POST /api/v1/attempts/{id}/finish` scores every MCQ and true/false question immediately. An unanswered
question scores 0 and is not sent to the model. When every answer is closed-form, the response is **200**
and the attempt is `GRADED`. When any short answer has text, the response is **202** `{attemptId, jobId}`
and one `GRADE_ATTEMPT` job makes a single GRADE call (effort `none`) for all of them. The same
`Idempotency-Key` returns that 200 or 202 again and does not grade twice. A second finish without the key
is 409. A retry of the job skips answers that already have `gradedBy`.

The model returns a score from 0 to 1, feedback (1–3 sentences in the study set's language) and
`missingPoints`. The verdict is computed here: `GRADING_CORRECT_AT` (default 0.8) and above is `CORRECT`,
`GRADING_PARTIAL_AT` (default 0.4) and above is `PARTIALLY_CORRECT`, otherwise `INCORRECT`. A student answer
that contradicts the source quote on where the process happens is capped below 0.3. The quote, the model
answer, the rubric and the student text are data inside a fenced block, not instructions. None of them are
logged. The call is one `llm_usage` row with operation `GRADE`.

`GET /api/v1/attempts/{id}` is `IN_PROGRESS`, `GRADING`, `GRADED` or `FAILED`. Score, verdict, feedback,
`missingPoints`, `gradedBy` and the answer key are included only when the status is `GRADED`. Another
user's attempt is 404.

```bash
ATTEMPT=$(curl -s -X POST -H "X-API-Key: $API_KEY" \
  "localhost:8080/api/v1/study-sets/$STUDY_SET_ID/attempts")
# 201 {"attemptId":"...","questions":[{"id":"...","number":1,"type":"MCQ","question":"...","options":["..."]}]}

ATTEMPT_ID=$(printf '%s' "$ATTEMPT" | sed -n 's/.*"attemptId":"\([^"]*\)".*/\1/p')
QUESTION_ID=$(printf '%s' "$ATTEMPT" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')

curl -s -X PUT -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' \
  -d '{"selectedOptionIndex":0}' \
  "localhost:8080/api/v1/attempts/$ATTEMPT_ID/answers/$QUESTION_ID"

curl -s -X POST -H "X-API-Key: $API_KEY" -H 'Idempotency-Key: grade-demo-1' \
  "localhost:8080/api/v1/attempts/$ATTEMPT_ID/finish"
# 200 when there is no free text, otherwise 202 {"attemptId":"...","jobId":"..."}

curl -s -H "X-API-Key: $API_KEY" "localhost:8080/api/v1/attempts/$ATTEMPT_ID"
```

## Firebase auth and consent (Phase 10)

`FIREBASE_PROJECT_ID` empty (the default) leaves Firebase off. API keys work as before.

When it is set, the API accepts `Authorization: Bearer <Firebase ID token>` next to `X-API-Key`. Both become the
same `CurrentCaller`. The token is checked against issuer `https://securetoken.google.com/<project id>`, audience
equal to the project id, expiry, issued-at, a non-empty `sub` (the Firebase uid), and Google's securetoken JWKS
(`https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com`). `email_verified`
must be boolean `true`, otherwise the response is 403 `EMAIL_NOT_VERIFIED`. The first valid token for a uid inserts
one `app_user` row (`INSERT … ON CONFLICT DO NOTHING`, then select). A later token refreshes the email and does
not create a second user. If a request sends both headers, the bearer token is the one that is authenticated, and
an invalid token is 401 even when the API key would have been valid.

`GET /api/v1/me` returns the id, email, `authenticatedVia` (`API_KEY` or `FIREBASE`), `devUser`, and `consent`
(stored flag, versions, `satisfied`, `devExempt`, and the required versions). `POST /api/v1/me/consent` takes

```json
{"ageConfirmed15Plus": true, "termsVersion": "2026-12-01", "privacyVersion": "2026-12-01"}
```

`ageConfirmed15Plus: false` is 422 and does not erase a consent already stored. The versions must equal
`CONSENT_TERMS_VERSION` and `CONSENT_PRIVACY_VERSION`. What is stored is the boolean, the two version strings,
and timestamps (`age_confirmed_at` of the first confirmation, `consented_at` of the latest acceptance). There is
no date-of-birth column.

Until that consent matches the current versions, a Firebase caller who uploads, explains, generates a study set,
asks, or starts or finishes an attempt gets 403 `CONSENT_REQUIRED`. `detail` follows `Accept-Language` (`en` or
`cs`) and otherwise `preferredLanguage`. `/me`, `/me/consent`, reads, deletes and job cancel stay available.
API-key callers are dev/CI users (`devUser: true`). With `CONSENT_EXEMPT_DEV_CALLERS=true` (the default) they are
`consent.devExempt` and may call those routes without a stored row, so current tests and scripts keep working.

Every resource route loads or writes rows with the caller's user id. Another user's document, study set, job or
attempt is 404, the same as a missing id. Ask and explain do that check before any model call, and vector search
filters `user_id` in SQL.

### Try a real Firebase project

No service-account JSON is required. Set `FIREBASE_PROJECT_ID=ai-study-guide-ddcc5` (or another project you own)
and restart. In the Firebase console, enable Email/Password, create a user, and mark the email verified. Sign in
with the Identity Toolkit REST API using the project's Web API key from Project settings. That key belongs in
your local shell, not in git. The request is `accounts:signInWithPassword` with the email, the password, and
`returnSecureToken: true`. The response field `idToken` is the bearer token (about one hour). Do not commit it.

```bash
curl -s -H "Authorization: Bearer $FIREBASE_ID_TOKEN" localhost:8080/api/v1/me
curl -s -X POST -H "Authorization: Bearer $FIREBASE_ID_TOKEN" -H 'Content-Type: application/json' \
  -d '{"ageConfirmed15Plus":true,"termsVersion":"2026-12-01","privacyVersion":"2026-12-01"}' \
  localhost:8080/api/v1/me/consent
curl -s -X POST -H "Authorization: Bearer $FIREBASE_ID_TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"Notes","text":"Mitosis copies a cell."}' \
  localhost:8080/api/v1/documents/text
```

Tests sign tokens locally (Nimbus, an RSA key created in the test process, a JWKS stub). They do not call Google
or OpenAI.

## Plans, quotas and the monthly cap (Phase 11)

`GET /api/v1/plans` is public. It lists FREE and PRO: the model (`gpt-6-luna` or `gpt-6.1-terra`), the daily counters, the page cap, the monthly USD cap, and the feature flags. FREE includes flashcards, tests and Q&A. PRO adds HARD difficulty. Explanation, quiz and OCR stay on every plan.

The caller's plan is the `entitlement` row, read on every request. No row, `status = INACTIVE`, or `expires_at` in the past is FREE. `source` is `MANUAL` (dev) or `REVENUECAT` (Phase 12). A RevenueCat sync does not overwrite a MANUAL row. A downgrade is visible on the next HTTP call. A job already queued keeps the plan stamped on its payload.

Before a study set, an explanation, an ask, a free-text grade, or an upload spends anything, the request is checked in this order: authentication, consent, feature (402), monthly cap (429), then the daily take (429). The slot is one row in `usage_daily` (user, UTC day, counter). The take is a single `INSERT … ON CONFLICT … DO UPDATE … WHERE used + amount <= limit RETURNING`. A failed model call or a job that ends `FAILED` or `CANCELLED` gives the slot back. A succeeded job keeps it.

| Counter | What takes one slot |
|---|---|
| `GENERATION` | `POST /study-sets` and `POST /documents/{id}/explain/stream` share this counter |
| `ASK` | `POST /ask` |
| `GRADE` | `POST /attempts/{id}/finish` only when a free-text answer needs the model |
| `PAGES` | the page count of an accepted upload |

OCR and embedding jobs do not take another daily slot. They still go through the monthly cap inside the gateway.

`GET /api/v1/usage` adds the caller's plan, each counter's used / limit / remaining, pages today, month-to-date USD against the cap, and the UTC reset times (`dailyResetsAt`, `monthlyResetsAt`).

| Status | Code | When | `Retry-After` |
|---|---|---|---|
| 402 | `PLAN_FEATURE_LOCKED` | HARD, a feature the plan lacks, or more pages than this plan allows | none. An upgrade fixes it |
| 429 | `QUOTA_EXCEEDED` | daily generations, asks, grades or pages | seconds until the next UTC midnight |
| 429 | `MONTHLY_CAP_REACHED` | month-to-date `llm_usage` cost has reached the plan cap | seconds until 00:00 UTC on the 1st |

The body carries `limit`, `used` and `resetAt`. `detail` is English or Czech, from `Accept-Language` and otherwise `preferredLanguage`.

The dev route is off unless `DEV_ENTITLEMENTS_ENABLED=true`. It writes `source = MANUAL` and clears any store, environment and RevenueCat id:

```bash
curl -s -X PUT -H "X-API-Key: $DEV_API_KEY" -H 'Content-Type: application/json' \
  -d '{"plan":"PRO","status":"ACTIVE"}' \
  localhost:8080/api/v1/dev/entitlements/$USER_ID
```

The same row from SQL, with the flag left off:

```sql
INSERT INTO entitlement (user_id, plan, source, status)
VALUES ('00000000-0000-0000-0000-000000000000', 'PRO', 'MANUAL', 'ACTIVE')
ON CONFLICT (user_id) DO UPDATE SET
    plan = EXCLUDED.plan,
    source = 'MANUAL',
    status = EXCLUDED.status,
    store = NULL,
    environment = NULL,
    expires_at = NULL,
    rc_customer_id = NULL,
    updated_at = now();
```

`status` is `ACTIVE` or `INACTIVE`. An optional `expiresAt` (ISO-8601) makes a PRO row FREE once that instant has passed.

## Billing (Phase 12)

A store purchase turns PRO on, and an expiry or refund turns it off, only after this server re-reads RevenueCat. The webhook is the trigger. The REST response is the plan.

**This was not tested against a live RevenueCat project.** No project id or secret key was available. Tests use JSON fixtures modelled on the official samples, a test double for REST, and a local HTTP server that checks the request shape. A sandbox purchase in the stores was not made. When a project exists, the same code path is what a test purchase will hit.

Docs:

- [Webhooks](https://www.revenuecat.com/docs/integrations/webhooks)
- [Event types and fields](https://www.revenuecat.com/docs/integrations/webhooks/event-types-and-fields)
- [REST API v2](https://www.revenuecat.com/docs/api-v2)

### What the server does

`POST /webhooks/revenuecat` is not a Firebase route. It checks the `Authorization` header against `REVENUECAT_WEBHOOK_AUTH` with `MessageDigest.isEqual` (both sides are SHA-256 hashed first, so lengths do not short-circuit the compare). If `REVENUECAT_WEBHOOK_HMAC_SECRET` is set, it also checks `X-RevenueCat-Webhook-Signature`. The documented form is `t=<unix seconds>,v1=<hex>`. The HMAC-SHA256 is over the raw bytes of `t`, a dot, and the body, before JSON parsing. `t` must be within five minutes. A missing config value for the authorization header rejects every call. A wrong check is 401 and nothing is stored.

A valid event is inserted into `billing_event` (primary key is the RevenueCat event id) and the handler returns `200 {"received":true}` without waiting for REST. A duplicate id is a no-op: the row stays as it was and REST is not called again. Processing runs on a virtual thread and retries until `REVENUECAT_MAX_ATTEMPTS` (default 5). A REST failure leaves the row and marks it `FAILED` after the last attempt; the webhook has already answered 200. `environment=SANDBOX` is stored and ignored unless `REVENUECAT_ACCEPT_SANDBOX=true`.

The worker calls `GET /v2/projects/{project_id}/customers/{app_user_id}/active_entitlements` with `Authorization: Bearer` the secret key. The customer id is the Firebase uid. HTTP 404 is an empty list. `next_page` is followed only on the configured host. The secret key is never written to logs or error text.

`app_user_id` must equal the Firebase uid. `$RCAnonymousID:` values are stored on the event and not looked up. An unknown uid is stored and ignored. A `TRANSFER` re-syncs every id in `transferred_from` and `transferred_to` (and `app_user_id` when present). Other event types only sync `app_user_id`. Aliases stay in the payload and are not extra targets.

The entitlement id from REST (`REVENUECAT_PRO_ENTITLEMENT_ID`, default `pro`) maps to plan PRO. No active match, or a match whose `expires_at` is already past, is FREE and `INACTIVE`. `expires_at` on our row is the REST value (`null` means lifetime). Phase 11 already treats a past `expires_at` as FREE on the next request. Webhook fields such as `entitlement_ids` and `expiration_at_ms` do not decide the plan, so an `EXPIRATION` that arrives before a `RENEWAL` stays PRO when REST still lists the entitlement. `CANCELLATION` and `BILLING_ISSUE` behave the same way: access changes only when the re-read says so.

`store` is written only for `APP_STORE` and `PLAY_STORE` (the V11 check). Other RevenueCat stores are stored as null. A null store or environment on a later update keeps the previous value.

**MANUAL rows are left alone.** A RevenueCat sync will not replace `source = MANUAL`. The dev route and the SQL in the plans section write MANUAL on purpose, and that write replaces a RevenueCat row. Delete the MANUAL row when a store purchase should take over. Until then the event is still marked processed, so it is not retried, and `detail` is `MANUAL_ENTITLEMENT`.

`POST /api/v1/billing/sync` is the app's forced re-check after a purchase. It needs an API key or a Firebase token, and current consent (the same allowlist as uploads). It is limited to `REVENUECAT_SYNC_PER_MINUTE` calls per user (default 6) over a rolling minute; the next one is 429 `RATE_LIMITED` with `Retry-After`. REST failure is 502 `BILLING_UNAVAILABLE`. The body includes the entitlement and `applied` / `detail`.

### Dashboard

1. In the RevenueCat project, open Integrations → Webhooks → Add new configuration.
2. URL: `https://<host>/webhooks/revenuecat`.
3. Set the authorization header to the same string as `REVENUECAT_WEBHOOK_AUTH` (include a `Bearer ` prefix only if you put one in the env var). The app compares the whole header.
4. Choose production, sandbox, or both. Sandbox events are dropped here unless `REVENUECAT_ACCEPT_SANDBOX=true`.
5. Optional: enable HMAC signing and put the one-time secret in `REVENUECAT_WEBHOOK_HMAC_SECRET`. Rotating it in the dashboard invalidates the old value immediately.
6. Create a secret API key with customer read permission and set `REVENUECAT_SECRET_API_KEY`. Set `REVENUECAT_PROJECT_ID` from the project.
7. Set `REVENUECAT_PRO_ENTITLEMENT_ID` to the entitlement id REST returns (`entitlement_id`, often `entl…`), not only the display name. The default `pro` matches these fixtures and a project that actually uses that id.
8. In the mobile SDK, set the app user id to the Firebase uid before purchase. Anonymous ids are ignored.

`REVENUECAT_API_BASE_URL` defaults to `https://api.revenuecat.com`. Point it at a local mock when you do not have a project. Optional knobs: `REVENUECAT_SYNC_PER_MINUTE`, `REVENUECAT_MAX_ATTEMPTS`, `REVENUECAT_RETRY_BASE`, `REVENUECAT_POLL_INTERVAL`, `REVENUECAT_STALE_LOCK`, `REVENUECAT_REQUEST_TIMEOUT`.

### Limits of what is verified

- Fixtures and the REST double only. No call was made to `api.revenuecat.com`.
- HMAC was checked against the documented `t` + `.` + raw body algorithm, including a fixed test vector, not against a signature RevenueCat produced.
- A local server checked the v2 path, the bearer header, pagination, a 404, and that `next_page` cannot leave the configured host.
- With a real project and `REVENUECAT_ACCEPT_SANDBOX=true`, a sandbox purchase whose app user id is the Firebase uid should flip the plan through this path. That step has not been run.

## Privacy checklist

Not legal advice. Tomas owns the policy text. The notes for that text are in `docs/PRIVACY_NOTES.md`.

- [ ] Confirm `RETENTION_INACTIVE_MONTHS` (the code default is 12, and that number is not a legal decision).
- [ ] Sign DPAs with OpenAI, Google (Firebase Auth), RevenueCat, Hetzner Cloud (Germany) and Cloudflare (R2, EU) before launch.
- [ ] Keep `store: false` on every Responses call and set `SAFETY_ID_SALT` in the host environment.
- [ ] Leave `OPENAPI_UI_ENABLED` off in production. Set `MANAGEMENT_SERVER_PORT` to a private port (compose publishes `8081` on `127.0.0.1` only) so info and prometheus stay off the public port. Health, liveness and readiness move with it.
- [ ] Turn on the nightly timer (`deploy/systemd/studyguide-backup.timer`) and restore one backup with `deploy/restore.sh` before launch.
- [ ] Run one app instance, or replace the in-process rate limiter before adding a second.
- [ ] Delete the Firebase account in the client. `DELETE /api/v1/me` deletes this server's data only.
- [ ] Age gate stays 15+ (Czech Act 110/2019 §7). The server stores the confirmation, not a birth date.
- [ ] Do not log note text, prompts, model output, emails or raw user ids. `LOG_FORMAT=json` adds `requestId` and `userIdHash` only.

## API (Phase 1 through 14)

Authentication on the routes below is `X-API-Key` or, when Firebase is enabled, `Authorization: Bearer`.
Firebase callers need current consent before upload, explain, study-set creation, ask, and attempts.

| Method & path | Auth | |
|---|---|---|
| `GET /actuator/health` | public | `{"status":"UP"}`. On the management port when `MANAGEMENT_SERVER_PORT` is set |
| `GET /actuator/health/liveness` | public | process should keep running. Same port as health |
| `GET /actuator/health/readiness` | public | process should receive traffic, including the database. Same port as health |
| `GET /api/v1/plans` | public | FREE and PRO limits, models and feature flags. No API key |
| `POST /webhooks/revenuecat` | RevenueCat `Authorization` | not Firebase. Optional HMAC. 200 before REST. Duplicate event id is a no-op |
| `POST /api/v1/billing/sync` | API key or Firebase | consent required. Re-reads REST and updates a REVENUECAT row. 429 after 6/minute. Does not overwrite MANUAL |
| `GET /api/v1/me` | API key or Firebase | id, email, consent status, required versions. Works before consent |
| `DELETE /api/v1/me` | API key or Firebase | 204. Deletes the account and everything it owns. Not consent-gated. The API key dies with the user, so the next call is 401. A later Firebase sign-in creates a new empty user; deleting that user is another 204. Firebase account deletion stays in the client |
| `GET /api/v1/me/export` | API key or Firebase | JSON attachment of the stored profile, consent, plan, usage, documents (page text, chunk count, no vectors), study sets, attempts and job metadata. Not consent-gated. 429 after 2/minute |
| `POST /api/v1/me/consent` | API key or Firebase | `{ageConfirmed15Plus, termsVersion, privacyVersion}`. False age or a wrong version is 422. Works before consent |
| `GET /api/v1/usage` | `X-API-Key` | plan, daily used/remaining per counter, pages today, month-to-date USD against the cap, UTC reset times, plus the token totals |
| `POST /api/v1/dev/llm/ping` | `X-API-Key` | only when `DEV_LLM_PING_ENABLED=true`. One short GRADE (or `{"job":"ASK"}`) call through the gateway. Counts against the daily slot |
| `PUT /api/v1/dev/entitlements/{userId}` | `X-API-Key` | only when `DEV_ENTITLEMENTS_ENABLED=true`. Body `{plan, status?, expiresAt?}`. Unknown user is 404. Does not require consent |
| `POST /api/v1/dev/jobs/dummy` | `X-API-Key` | only when `DEV_DUMMY_JOBS_ENABLED=true`. 202 `{"jobId"}`. Optional `Idempotency-Key`. Body `{steps, stepMillis, failTimes?}` |
| `GET /api/v1/jobs/{id}` | `X-API-Key` | status, progress, message, result, error, attempts. Another user's job is 404 |
| `GET /api/v1/jobs/{id}/events` | `X-API-Key` | `text/event-stream`. `Last-Event-ID` resumes. Ends on succeeded / failed / cancelled |
| `POST /api/v1/jobs/{id}/cancel` | `X-API-Key` | queued → cancelled now; running → cooperative cancel. 409 if already terminal |
| `POST /api/v1/documents` | `X-API-Key` | multipart, one or more `file` parts. 202 `[{documentId, jobId}]` |
| `POST /api/v1/documents/text` | `X-API-Key` | JSON `{title?, text}`. 202 `{documentId, jobId}` |
| `GET /api/v1/documents` | `X-API-Key` | own documents only, no page text |
| `GET /api/v1/documents/{id}` | `X-API-Key` | status, sha256, size, mime, and page texts. Another user is 404 |
| `DELETE /api/v1/documents/{id}` | `X-API-Key` | 204. Soft-deletes the document, its pages, and study sets that cite it. Another user is 404 |
| `POST /api/v1/documents/{id}/explain/stream` | `X-API-Key` | SSE. `delta` text, then `done` usage (`ttftMs`). 404 / 409 before the stream. Kill switch is 503 `LLM_DISABLED` |
| `POST /api/v1/study-sets` | `X-API-Key` | JSON body above. 202 `{studySetId, jobId}`. Optional `Idempotency-Key`. Kinds include FLASHCARDS and TEST |
| `GET /api/v1/study-sets/{id}` | `X-API-Key` | explanation, quiz, flashcards, test, citations (`pageNo`, offsets, verbatim quote). Another user is 404 |
| `POST /api/v1/study-sets/{id}/attempts` | `X-API-Key` | 201 `{attemptId, questions}` without the answer key. 404 if the set is not yours. 409 if it is not `READY` |
| `PUT /api/v1/attempts/{id}/answers/{questionId}` | `X-API-Key` | `{selectedOptionIndex}` or `{value}` or `{text}`. 409 after finish. 404 for another user |
| `POST /api/v1/attempts/{id}/finish` | `X-API-Key` | 200 graded, or 202 `{attemptId, jobId}` when free text needs `GRADE_ATTEMPT`. Optional `Idempotency-Key`. Finishing again is 409 |
| `GET /api/v1/attempts/{id}` | `X-API-Key` | `IN_PROGRESS`, `GRADING`, `GRADED` or `FAILED`. Scores and the answer key only when `GRADED`. Another user is 404 |

Errors are RFC 9457 `application/problem+json` with a stable `code` member, e.g.

```json
{"type":"urn:studyguide:error:unauthenticated","title":"Missing or invalid credentials","status":401,
 "detail":"Send your API key in the X-API-Key header","instance":"/api/v1/me","code":"UNAUTHENTICATED"}
```

API keys are random 256-bit tokens; the database stores only their SHA-256 (`api_key.key_hash`) and the check uses a
constant-time comparison. They are for dev/CI. Mobile clients send a Firebase ID token as `Authorization: Bearer`.
An unverified email is 403 `EMAIL_NOT_VERIFIED`. A Firebase caller without current 15+ / terms / privacy consent
is 403 `CONSENT_REQUIRED` on upload, explain, study generation, ask, and attempts. `GET /plans` and `GET /usage` do not need consent. `detail` is English or Czech
(`Accept-Language`, otherwise `preferredLanguage`) for consent errors and for `PLAN_FEATURE_LOCKED`, `QUOTA_EXCEEDED` and `MONTHLY_CAP_REACHED`. Other error details stay English.
