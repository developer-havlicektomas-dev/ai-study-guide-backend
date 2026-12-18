#!/usr/bin/env bash
# Restore an encrypted custom-format dump into a target database.
# Requires --yes. Without it the script exits before reading the backup.
#
# Usage:
#   restore.sh --yes <file.dump.enc | s3://bucket/key> <target-database>
#
# BACKUP_PG_MODE=docker (default) uses compose.prod.yaml. Stop the app first so
# --clean can drop objects. BACKUP_PG_MODE=local uses PGHOST PGPORT PGUSER PGPASSWORD
# and the target database name on the command line.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

usage() {
  echo "Usage: restore.sh --yes <backup.dump.enc|s3://bucket/key> <target-database>" >&2
  exit 2
}

yes=0
args=()
for arg in "$@"; do
  if [[ "$arg" == "--yes" ]]; then
    yes=1
  else
    args+=("$arg")
  fi
done

if [[ "$yes" -ne 1 ]]; then
  echo "Refusing to restore without --yes. This replaces objects in the target database." >&2
  exit 2
fi
if [[ "${#args[@]}" -ne 2 ]]; then
  usage
fi

source="${args[0]}"
target_db="${args[1]}"
if ! [[ "$target_db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
  echo "Target database name must be a plain identifier" >&2
  exit 2
fi
if [[ -z "${BACKUP_PASSPHRASE:-}" ]]; then
  echo "Set BACKUP_PASSPHRASE (the passphrase that encrypted this backup)" >&2
  exit 1
fi

MODE="${BACKUP_PG_MODE:-docker}"
COMPOSE_FILE="${BACKUP_COMPOSE_FILE:-$ROOT/compose.prod.yaml}"
PG_USER="${BACKUP_PG_USER:-ai_study_guide}"

umask 077
workdir="$(mktemp -d)"
cleanup() { rm -rf "$workdir"; }
trap cleanup EXIT
encrypted="$workdir/backup.dump.enc"
dump="$workdir/backup.dump"

case "$source" in
  s3://*)
    : "${R2_ACCOUNT_ID:?set R2_ACCOUNT_ID}"
    : "${R2_ACCESS_KEY_ID:?set R2_ACCESS_KEY_ID}"
    : "${R2_SECRET_ACCESS_KEY:?set R2_SECRET_ACCESS_KEY}"
    export AWS_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID"
    export AWS_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY"
    export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-auto}"
    endpoint="https://${R2_ACCOUNT_ID}.eu.r2.cloudflarestorage.com"
    aws s3 cp "$source" "$encrypted" --endpoint-url "$endpoint" --only-show-errors
    ;;
  *)
    if [[ ! -f "$source" ]]; then
      echo "Backup file not found: $source" >&2
      exit 1
    fi
    cp "$source" "$encrypted"
    ;;
esac

openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -salt \
  -pass env:BACKUP_PASSPHRASE \
  -in "$encrypted" -out "$dump"

echo "Restoring into database $target_db (mode $MODE)"

run_restore() {
  local status
  set +e
  case "$MODE" in
    docker)
      exec_env=()
      if [[ -n "${DB_PASSWORD:-}" ]]; then
        exec_env+=(-e "PGPASSWORD=${DB_PASSWORD}")
      fi
      docker compose -f "$COMPOSE_FILE" exec -T "${exec_env[@]}" postgres \
        pg_restore --clean --if-exists --no-owner --no-privileges \
        --username="$PG_USER" --dbname="$target_db" <"$dump"
      status=$?
      ;;
    local)
      : "${PGHOST:?set PGHOST}"
      : "${PGPORT:?set PGPORT}"
      : "${PGUSER:?set PGUSER}"
      : "${PGPASSWORD:?set PGPASSWORD}"
      export PGHOST PGPORT PGUSER PGPASSWORD
      pg_restore --clean --if-exists --no-owner --no-privileges --dbname="$target_db" "$dump"
      status=$?
      ;;
    *)
      echo "BACKUP_PG_MODE must be docker or local" >&2
      exit 1
      ;;
  esac
  set -e
  if [[ "$status" -gt 1 ]]; then
    echo "pg_restore failed (exit $status)" >&2
    exit "$status"
  fi
  if [[ "$status" -eq 1 ]]; then
    echo "pg_restore finished with warnings (exit 1). Check the summary below."
  fi
}

psql_exec() {
  local extra=()
  if [[ "${1:-}" == "--tuples" ]]; then
    extra=(-tA)
    shift
  fi
  case "$MODE" in
    docker)
      exec_env=()
      if [[ -n "${DB_PASSWORD:-}" ]]; then
        exec_env+=(-e "PGPASSWORD=${DB_PASSWORD}")
      fi
      docker compose -f "$COMPOSE_FILE" exec -T "${exec_env[@]}" postgres \
        psql --username="$PG_USER" --dbname="$target_db" --no-psqlrc -v ON_ERROR_STOP=1 "${extra[@]}" -c "$1"
      ;;
    local)
      psql --dbname="$target_db" --no-psqlrc -v ON_ERROR_STOP=1 "${extra[@]}" -c "$1"
      ;;
  esac
}

run_restore

echo
echo "Extensions"
psql_exec "SELECT extname, extversion FROM pg_extension ORDER BY 1;"
echo
echo "Tables"
psql_exec "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY 1;"

vector_count="$(psql_exec --tuples "SELECT count(*) FROM pg_extension WHERE extname = 'vector';" | tr -d '[:space:]')"
if [[ "$vector_count" != "1" ]]; then
  echo "vector extension is missing after restore" >&2
  exit 1
fi
echo "vector extension: present"
