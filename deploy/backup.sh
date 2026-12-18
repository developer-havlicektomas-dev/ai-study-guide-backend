#!/usr/bin/env bash
# Nightly Postgres backup: custom-format dump, AES-256-CBC, then EU Cloudflare R2.
# BACKUP_PG_MODE=docker (default) dumps via compose.prod.yaml.
# BACKUP_PG_MODE=local uses pg_dump and PGHOST PGPORT PGDATABASE PGUSER PGPASSWORD.
# Set BACKUP_TARGET_DIR to write the encrypted file locally and skip R2.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

MODE="${BACKUP_PG_MODE:-docker}"
RETENTION="${BACKUP_RETENTION_DAYS:-30}"
COMPOSE_FILE="${BACKUP_COMPOSE_FILE:-$ROOT/compose.prod.yaml}"
PG_USER="${BACKUP_PG_USER:-ai_study_guide}"
PG_DB="${BACKUP_PG_DATABASE:-ai_study_guide}"

if ! [[ "$RETENTION" =~ ^[0-9]+$ ]]; then
  echo "BACKUP_RETENTION_DAYS must be a non-negative integer" >&2
  exit 1
fi
if [[ -z "${BACKUP_PASSPHRASE:-}" ]]; then
  echo "Set BACKUP_PASSPHRASE" >&2
  exit 1
fi

umask 077
workdir="$(mktemp -d)"
cleanup() { rm -rf "$workdir"; }
trap cleanup EXIT

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
name="ai-study-guide-${stamp}.dump.enc"
dump="$workdir/backup.dump"
encrypted="$workdir/$name"

case "$MODE" in
  docker)
    exec_env=()
    if [[ -n "${DB_PASSWORD:-}" ]]; then
      exec_env+=(-e "PGPASSWORD=${DB_PASSWORD}")
    fi
    docker compose -f "$COMPOSE_FILE" exec -T "${exec_env[@]}" postgres \
      pg_dump --format=custom --username="$PG_USER" --dbname="$PG_DB" >"$dump"
    ;;
  local)
    : "${PGHOST:?set PGHOST}"
    : "${PGPORT:?set PGPORT}"
    : "${PGDATABASE:?set PGDATABASE}"
    : "${PGUSER:?set PGUSER}"
    : "${PGPASSWORD:?set PGPASSWORD}"
    export PGHOST PGPORT PGDATABASE PGUSER PGPASSWORD
    pg_dump --format=custom --file "$dump"
    ;;
  *)
    echo "BACKUP_PG_MODE must be docker or local" >&2
    exit 1
    ;;
esac

if [[ ! -s "$dump" ]]; then
  echo "pg_dump wrote an empty file" >&2
  exit 1
fi

openssl enc -aes-256-cbc -pbkdf2 -iter 600000 -salt \
  -pass env:BACKUP_PASSPHRASE \
  -in "$dump" -out "$encrypted"

prune_local() {
  local dir="$1"
  find "$dir" -maxdepth 1 -type f -name 'ai-study-guide-*.dump.enc' -mtime +"$RETENTION" -print -delete
}

if [[ -n "${BACKUP_TARGET_DIR:-}" ]]; then
  mkdir -p "$BACKUP_TARGET_DIR"
  cp "$encrypted" "$BACKUP_TARGET_DIR/$name"
  chmod 600 "$BACKUP_TARGET_DIR/$name"
  echo "Wrote $BACKUP_TARGET_DIR/$name"
  prune_local "$BACKUP_TARGET_DIR"
  exit 0
fi

: "${R2_ACCOUNT_ID:?set R2_ACCOUNT_ID}"
: "${R2_BUCKET:?set R2_BUCKET}"
: "${R2_ACCESS_KEY_ID:?set R2_ACCESS_KEY_ID}"
: "${R2_SECRET_ACCESS_KEY:?set R2_SECRET_ACCESS_KEY}"

export AWS_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID"
export AWS_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-auto}"
endpoint="https://${R2_ACCOUNT_ID}.eu.r2.cloudflarestorage.com"
dest="s3://${R2_BUCKET}/postgres/${name}"

aws s3 cp "$encrypted" "$dest" --endpoint-url "$endpoint" --only-show-errors
echo "Uploaded $dest"

cutoff_epoch="$(date -d "-${RETENTION} days" +%s)"
list="$(aws s3 ls "s3://${R2_BUCKET}/postgres/" --endpoint-url "$endpoint" || true)"
if [[ -n "$list" ]]; then
  while read -r day time size key; do
    [[ "${key:-}" == ai-study-guide-*.dump.enc ]] || continue
    file_epoch="$(date -d "$day $time" +%s)"
    if (( file_epoch < cutoff_epoch )); then
      aws s3 rm "s3://${R2_BUCKET}/postgres/${key}" --endpoint-url "$endpoint" --only-show-errors
      echo "Pruned s3://${R2_BUCKET}/postgres/${key}"
    fi
  done <<<"$list"
fi
