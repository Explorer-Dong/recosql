#!/usr/bin/env bash
# Contract-aware fragment repair loop A/B experiment.
#
# Config A (vanilla): --enable-fragment-repair false  (direct validation only)
# Config B (repair):   --enable-fragment-repair true  (failures fed back into prompts)
#
# Usage: scripts/run_repair_ab.sh <dbms> <seed> <repair(0|1)> <queries> [extra general args...]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ROOT_DIR="$(cd "${PROJECT_DIR}/.." && pwd)"

cd "${PROJECT_DIR}"

DBMS="${1:?dbms}"
SEED="${2:?seed}"
REPAIR="${3:?repair flag 0|1}"
QUERIES="${4:-40}"
shift 4 || true

MAX_DBS="${SQLANCER_MAX_DBS:-4}"

mkdir -p "${ROOT_DIR}/new-sys-logs/legacy/repair-ab"

TAG="${SQLANCER_TAG:-repair${REPAIR}}"
OUT="${ROOT_DIR}/new-sys-logs/legacy/repair-ab/${DBMS}-seed${SEED}-${TAG}.log"

wait_for_port() {
  local host="$1"
  local port="$2"
  local timeout="${3:-180}"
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

case "${DBMS}" in
  crate)
    (cd "${ROOT_DIR}" && docker compose up -d crate)
    wait_for_port "127.0.0.1" 10004 180
    sleep "${READY_DELAY:-10}"
    ;;
  cockroachdb)
    (cd "${ROOT_DIR}" && docker compose up -d cockroachdb)
    wait_for_port "127.0.0.1" 10011 180
    sleep "${READY_DELAY:-2}"
    ;;
  tidb)
    (cd "${ROOT_DIR}" && docker compose up -d tidb)
    wait_for_port "127.0.0.1" 10013 180
    sleep "${READY_DELAY:-8}"
    ;;
  monetdb)
    (cd "${ROOT_DIR}" && docker compose up -d monetdb)
    wait_for_port "127.0.0.1" 10021 180
    sleep "${READY_DELAY:-5}"
    ;;
esac

SQLANCER_DBMS="${DBMS}" \
SQLANCER_QUERIES="${QUERIES}" \
SQLANCER_TRIES=1 \
SQLANCER_THREADS=1 \
SQLANCER_SEED="${SEED}" \
SQLANCER_LEARNING_INTERVAL=0 \
SQLANCER_MAX_DBS="${MAX_DBS}" \
  scripts/run_shqvel_repro.sh \
  --enable-fragment-repair "$( [[ "${REPAIR}" == "1" ]] && echo true || echo false )" \
  "$@" \
  > "${OUT}" 2>&1

echo "wrote ${OUT}"
