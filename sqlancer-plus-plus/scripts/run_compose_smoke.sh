#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ROOT_DIR="$(cd "${PROJECT_DIR}/.." && pwd)"

if [[ -f "${ROOT_DIR}/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "${ROOT_DIR}/.env"
  set +a
fi

DBMS="${1:-cockroachdb}"
TRIES="${SQLANCER_TRIES:-1}"
QUERIES="${SQLANCER_QUERIES:-10}"
THREADS="${SQLANCER_THREADS:-1}"
SEED="${SQLANCER_SEED:-20260828}"
ORACLE="${SQLANCER_ORACLE:-WHERE}"
RUN_ID="${RUN_ID:-$(date '+%Y%m%d-%H%M%S')}"

case "${DBMS}" in
  crate)
    SERVICE="crate"
    PORT="10004"
    READY_DELAY="${READY_DELAY:-10}"
    ;;
  cockroachdb)
    SERVICE="cockroachdb"
    PORT="10011"
    READY_DELAY="${READY_DELAY:-2}"
    ;;
  tidb)
    SERVICE="tidb"
    PORT="10013"
    READY_DELAY="${READY_DELAY:-8}"
    ;;
  monetdb)
    SERVICE="monetdb"
    PORT="10021"
    READY_DELAY="${READY_DELAY:-5}"
    ;;
  *)
    echo "Unsupported compose DBMS: ${DBMS}" >&2
    echo "Supported: crate, cockroachdb, tidb, monetdb" >&2
    exit 2
    ;;
esac

wait_for_port() {
  local host="$1"
  local port="$2"
  local timeout="${3:-120}"
  local start
  start="$(date +%s)"
  while true; do
    if timeout 1 bash -c "cat < /dev/null > /dev/tcp/${host}/${port}" 2>/dev/null; then
      return 0
    fi
    if (( "$(date +%s)" - start >= timeout )); then
      echo "Timed out waiting for ${host}:${port}" >&2
      return 1
    fi
    sleep 1
  done
}

cd "${ROOT_DIR}"
docker compose up -d "${SERVICE}"
wait_for_port "127.0.0.1" "${PORT}" 180
sleep "${READY_DELAY}"

cd "${PROJECT_DIR}"
mkdir -p "${ROOT_DIR}/new-sys-logs/legacy/smokes/compose-smokes/${DBMS}-${RUN_ID}"
LOG_FILE="${ROOT_DIR}/new-sys-logs/legacy/smokes/compose-smokes/${DBMS}-${RUN_ID}/sqlancer.out"

set +e
java -jar target/sqlancer-2.0.0.jar \
  --num-threads "${THREADS}" \
  --num-tries "${TRIES}" \
  --num-queries "${QUERIES}" \
  --max-generated-databases 1 \
  --random-seed "${SEED}" \
  --print-progress-information false \
  general \
  --database-engine "${DBMS}" \
  --oracle "${ORACLE}" >"${LOG_FILE}" 2>&1
STATUS="$?"
set -e

if [[ -d logs/general ]]; then
  cp -a logs/general "${ROOT_DIR}/new-sys-logs/legacy/smokes/compose-smokes/${DBMS}-${RUN_ID}/"
fi

echo "DBMS=${DBMS}"
echo "STATUS=${STATUS}"
echo "LOG=${LOG_FILE}"
exit "${STATUS}"
