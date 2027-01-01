# Privacy notes for the policy author

These notes describe what this server does today. They are **not legal advice** and they are not the privacy policy. Tomas owns the policy text. Confirm the retention number and sign the processor agreements before launch.

Audience: students 15 and older. Czech Act 110/2019 §7 sets 15 as the age at which a child can consent to information-society services. The app asks the student to confirm they are 15 or older. It does not ask for, and does not store, a birth date.

## What is stored

| Data | Where | How long |
|---|---|---|
| Account id, Firebase uid, email, preferred language | `app_user` | Until `DELETE /api/v1/me`, or until the student is inactive and a later decision says to delete the account. Inactive retention (below) does **not** delete the account |
| "I am 15+" plus the terms and privacy versions the student accepted | columns on `app_user`. Only the latest acceptance is kept | Same as the account |
| Plan, source (manual or RevenueCat), status, store, expiry, RevenueCat customer id | `entitlement` | Same as the account |
| Daily quota counts (generations, asks, grades, pages) | `usage_daily` | Same as the account |
| Document title, language, subject, mime, size, sha256, status | `document` | Until the student deletes the document or the account, or until inactive retention removes it |
| Extracted page text | `document_page` | Same as the document. Original image and PDF bytes are not kept |
| Note chunks and their embeddings | `document_chunk` (pgvector) | Same as the document. The export lists a chunk count and does not include the vectors |
| Study sets, quiz questions, the student's answers and grades | `study_set`, `quiz_attempt`, `attempt_answer` | Same as the account, and removed by inactive retention |
| Job status, progress, error code | `job`, `job_event` | Same as the account. The export omits the payload and the result |
| Token counts and USD cost of model calls | `llm_usage` | The row stays after account deletion with the user id cleared, so the monthly budget still adds up. It no longer names the student |
| Billing event id, type, status | `billing_event` | The event id stays so a repeated RevenueCat delivery is still a no-op. Account deletion clears the user id and replaces the payload with `{"redacted":true}` |

`last_active_at` is the last UTC day the API saw the student. It is updated at most once per day.

## What is not stored

- The original photo, scan or PDF. The temp file is deleted when extraction finishes, when the account is deleted, when a failed extract is purged, or when the temp sweeper sees a stale file.
- A birth date, or any age other than the boolean "confirmed 15+".
- The Firebase password or the Firebase refresh token. This server sees a Firebase ID token on the request and does not store it.
- OpenAI conversation state. Every Responses API call sends `store: false`.
- The raw user id or the email on an OpenAI call. The safety identifier is HMAC-SHA256 of the user id with `SAFETY_ID_SALT`. The embeddings API has no safety-identifier field; the same hash is sent as `user`.
- Note text, prompts or model output in logs or in metric tags.

## How long notes stay

`RETENTION_INACTIVE_MONTHS` defaults to **12**. That number is a placeholder. Tomas still has to confirm it. The daily job then deletes documents, page text, chunks, study sets, attempts and jobs of a student with no API activity for that long. The account, the consent flag, the plan and the anonymised cost rows stay.

`RETENTION_FAILED_HOURS` defaults to **24**. A document that failed, or whose extract job failed or was cancelled, loses its pages, chunks and temp file after that. The document row stays so the id is not reused.

Temp directories older than `UPLOAD_SWEEP_AGE` (default 15 minutes) are removed on the same run.

The job runs on `RETENTION_CRON` (default 03:15). An advisory lock makes a second overlapping run skip. It logs counts only.

## Lawful basis

The service is provided under a contract: the student uses the app to turn their notes into study material. Consent is the basis only for optional processing. Version 1 has no optional processing, so there is no extra consent checkbox. The 15+ confirmation and the acceptance of the terms are recorded so the server can show that the student agreed to the contract.

## User rights and the endpoints that serve them

| Right | How it is done here |
|---|---|
| Access and portability | `GET /api/v1/me/export` returns a JSON file. It is not consent-gated. It is limited to 2 downloads per minute per user |
| Erasure | `DELETE /api/v1/me` deletes the account in one transaction and then the temp files. It is not consent-gated, so a student can delete without accepting a new policy. Returns 204. Deleting the Firebase account is done by the client; this server does not call the Firebase Admin SDK |
| Rectification | Preferred language and a new consent record are the fields the student can change. Note text is replaced by uploading again and deleting the old document |
| Restriction / objection | Not a separate switch in v1. Deletion is the way to stop processing |

Idempotency of deletion: an API key is deleted with the user, so a second call with that key is 401. A later Firebase sign-in creates a new empty user, and deleting that user is another 204.

## Processors to put under a DPA before launch

| Processor | Role | What they receive |
|---|---|---|
| OpenAI | Model calls (chat, structured output, streaming, OCR, embeddings) | The prompt or the page image, with `store: false` and a hashed safety id. No email |
| Google (Firebase Authentication) | Sign-in | The student creates the Firebase account in the client. This server validates the ID token |
| RevenueCat | Subscriptions | The Firebase uid as the app user id, and the webhook payload. Account deletion clears that id from stored events |
| Hetzner Cloud (Germany) | Hosting the API and Postgres | The database above |
| Cloudflare R2 (EU) | Backups | Backup copies of that database. Confirm the bucket location is EU before the first backup |

## Ops that touch personal data

- Logs: plain text in development. `LOG_FORMAT=json` selects ECS JSON. Boot 4 applies that switch from `META-INF/spring.factories` before logging starts. Each line can carry `requestId` and `userIdHash`. It must not carry note text, email or the raw id. `ASK_EMBEDDINGS=hash` writes an `llm_usage` row with model `hash`, 0 tokens and $0; it does not bill `text-embedding-3-small`.
- Metrics: token counts, USD cost, job latency and outcome, quota rejections. Tags are job, model, plan and outcome. With no `MANAGEMENT_SERVER_PORT`, only `/actuator/health` is on the API port. Setting that port moves health, info and prometheus onto it. Do not publish the management port.
- Rate limits (uploads, ask, explain, export, billing sync) are in-process. One instance. A 429 carries `Retry-After` and a ProblemDetail in English or Czech.
- The API contract the client generates from is `docs/openapi.json`. Swagger UI stays off unless `OPENAPI_UI_ENABLED=true`.
