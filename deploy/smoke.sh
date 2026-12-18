#!/usr/bin/env bash
# Full-flow check against a running server.
#
#   BASE_URL=https://api.example.com \
#   MANAGEMENT_URL=http://127.0.0.1:8081 \
#   API_KEY='...' \
#   SMOKE_SKIP_LLM=false \
#   deploy/smoke.sh
#
# MANAGEMENT_URL defaults to BASE_URL. In production, health is on the loopback management port.
# Study sets are POST /api/v1/study-sets with {"documentIds":[id]}. There is no
# POST /api/v1/documents/{id}/study-sets route.
# SMOKE_SKIP_LLM=true skips study generation and POST /api/v1/ask.
set -euo pipefail

BASE_URL="${BASE_URL:?set BASE_URL}"
MANAGEMENT_URL="${MANAGEMENT_URL:-$BASE_URL}"
API_KEY="${API_KEY:?set API_KEY}"
SMOKE_SKIP_LLM="${SMOKE_SKIP_LLM:-false}"

BASE_URL="${BASE_URL%/}"
MANAGEMENT_URL="${MANAGEMENT_URL%/}"

command -v curl >/dev/null
command -v python3 >/dev/null

json_field() {
  python3 -c 'import json,sys
data=json.load(sys.stdin)
cur=data
for part in sys.argv[1].split("."):
    cur=cur[part]
print(cur)' "$1"
}

require_up() {
  local url="$1"
  local body status
  body="$(curl -fsS "$url")"
  status="$(printf '%s' "$body" | json_field status)"
  if [[ "$status" != "UP" ]]; then
    echo "Expected UP from $url" >&2
    printf '%s\n' "$body" >&2
    exit 1
  fi
  echo "UP $url"
}

doc_id=""
cleanup() {
  if [[ -n "$doc_id" ]]; then
    curl -sS -o /dev/null -X DELETE -H "X-API-Key: $API_KEY" "$BASE_URL/api/v1/documents/$doc_id" || true
  fi
}
trap cleanup EXIT

require_up "$MANAGEMENT_URL/actuator/health"
require_up "$MANAGEMENT_URL/actuator/health/liveness"
require_up "$MANAGEMENT_URL/actuator/health/readiness"

code="$(curl -sS -o /dev/null -w '%{http_code}' "$BASE_URL/api/v1/documents")"
if [[ "$code" != "401" ]]; then
  echo "Unauthenticated GET /api/v1/documents returned $code, expected 401" >&2
  exit 1
fi
echo "401 GET /api/v1/documents"

created="$(curl --fail-with-body -sS -X POST \
  -H "X-API-Key: $API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"title":"smoke","text":"Mitosis copies a cell. The nucleus divides before the cell splits."}' \
  "$BASE_URL/api/v1/documents/text")"
doc_id="$(printf '%s' "$created" | json_field documentId)"
echo "Uploaded document $doc_id"

ready=0
for _ in $(seq 1 45); do
  body="$(curl --fail-with-body -sS -H "X-API-Key: $API_KEY" "$BASE_URL/api/v1/documents/$doc_id")"
  status="$(printf '%s' "$body" | json_field status)"
  echo "document $status"
  if [[ "$status" == "READY" ]]; then
    ready=1
    break
  fi
  if [[ "$status" == "FAILED" ]]; then
    printf '%s\n' "$body" >&2
    exit 1
  fi
  sleep 2
done
if [[ "$ready" -ne 1 ]]; then
  echo "Document did not become READY" >&2
  exit 1
fi

if [[ "$SMOKE_SKIP_LLM" != "true" ]]; then
  study="$(curl --fail-with-body -sS -X POST \
    -H "X-API-Key: $API_KEY" \
    -H 'Content-Type: application/json' \
    -d "{\"documentIds\":[\"$doc_id\"],\"kinds\":[\"EXPLANATION\",\"QUIZ\"],\"quizSize\":3,\"language\":\"en\"}" \
    "$BASE_URL/api/v1/study-sets")"
  study_id="$(printf '%s' "$study" | json_field studySetId)"
  echo "Study set $study_id"
  ready=0
  for _ in $(seq 1 60); do
    body="$(curl --fail-with-body -sS -H "X-API-Key: $API_KEY" "$BASE_URL/api/v1/study-sets/$study_id")"
    status="$(printf '%s' "$body" | json_field status)"
    echo "study set $status"
    if [[ "$status" == "READY" ]]; then
      ready=1
      break
    fi
    if [[ "$status" == "FAILED" ]]; then
      printf '%s\n' "$body" >&2
      exit 1
    fi
    sleep 5
  done
  if [[ "$ready" -ne 1 ]]; then
    echo "Study set did not become READY" >&2
    exit 1
  fi

  ask_out="$(mktemp)"
  curl --fail-with-body -sS -N --max-time 180 -X POST \
    -H "X-API-Key: $API_KEY" \
    -H 'Content-Type: application/json' \
    -H 'Accept: text/event-stream' \
    -d "{\"question\":\"What does mitosis do?\",\"documentIds\":[\"$doc_id\"],\"language\":\"en\"}" \
    "$BASE_URL/api/v1/ask" | tee "$ask_out"
  if ! grep -E -q '^event:[[:space:]]*done([[:space:]]|$)' "$ask_out"; then
    echo "POST /api/v1/ask did not include an SSE done event" >&2
    exit 1
  fi
  rm -f "$ask_out"
  echo "ask stream included done"
else
  echo "SMOKE_SKIP_LLM=true, skipped study generation and ask"
fi

export_body="$(curl --fail-with-body -sS -H "X-API-Key: $API_KEY" "$BASE_URL/api/v1/me/export")"
printf '%s' "$export_body" | DOC_ID="$doc_id" python3 -c 'import json,os,sys
data=json.load(sys.stdin)
wanted=os.environ["DOC_ID"]
ids=[item.get("id") for item in data.get("documents", [])]
if wanted not in ids:
    raise SystemExit("export JSON did not contain document "+wanted)
'
echo "export contained the document"

code="$(curl -sS -o /dev/null -w '%{http_code}' -X DELETE -H "X-API-Key: $API_KEY" "$BASE_URL/api/v1/documents/$doc_id")"
if [[ "$code" != "204" ]]; then
  echo "DELETE /api/v1/documents/$doc_id returned $code, expected 204" >&2
  exit 1
fi
echo "204 DELETE document"
doc_id=""
echo "smoke ok"
