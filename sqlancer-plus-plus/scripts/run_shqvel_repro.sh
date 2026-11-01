#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ROOT_DIR="$(cd "${PROJECT_DIR}/.." && pwd)"

cd "${PROJECT_DIR}"

if [[ -f "${ROOT_DIR}/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "${ROOT_DIR}/.env"
  set +a
fi

# Learning uses Codex task/result files, never provider APIs.
unset OPENAI_API_KEY OPENAI_BASE_URL OPENAI_CHAT_COMPLETIONS_URL OPENAI_MODEL OPENAI_MODEL_MINI
unset OPENAI_REASONING_EFFORT OPENAI_REASONING_EFFORT_MINI OPENAI_TIMEOUT_SECONDS SHQVEL_LLM_TIMEOUT_SECONDS

export PYTHONPATH="${PROJECT_DIR}/.pydeps:${PYTHONPATH:-}"
export PYTHON_BIN="${PYTHON_BIN:-${PROJECT_DIR}/.venv/bin/python}"

# Each pending learning task is executed by its own Codex CLI agent session.
command -v codex >/dev/null || { echo "Codex CLI is required for learning" >&2; exit 1; }
command -v flock >/dev/null || { echo "flock is required for Codex tasks" >&2; exit 1; }
command -v pkill >/dev/null || { echo "pkill is required for cleanup" >&2; exit 1; }
TASK_DIR="${CODEX_TASK_DIR:-${PROJECT_DIR}/codex-tasks}"
if [[ "$TASK_DIR" != /* ]]; then
  TASK_DIR="${PROJECT_DIR}/$TASK_DIR"
fi
mkdir -p "$TASK_DIR"
export CODEX_TASK_DIR="$TASK_DIR"
bash "${SCRIPT_DIR}/run_codex_tasks.sh" --watch > "$TASK_DIR/runner.log" 2>&1 &
RUNNER_PID=$!
cleanup_runner() {
  pkill -TERM -P "$RUNNER_PID" 2>/dev/null || true
  kill "$RUNNER_PID" 2>/dev/null || true
  wait "$RUNNER_PID" 2>/dev/null || true
}
trap cleanup_runner EXIT

DBMS="${SQLANCER_DBMS:-duckdb}"
ORACLE="${SQLANCER_ORACLE:-WHERE}"
TRIES="${SQLANCER_TRIES:-1}"
QUERIES="${SQLANCER_QUERIES:-100}"
THREADS="${SQLANCER_THREADS:-1}"
SEED="${SQLANCER_SEED:-42}"
LEARNING_INTERVAL="${SQLANCER_LEARNING_INTERVAL:-0}"
MAX_DBS="${SQLANCER_MAX_DBS:-1}"

# Extra MainOptions flags placed before the `general` subcommand, e.g.
# SQLANCER_MAIN_ARGS="--debug-logs"
read -r -a MAIN_ARGS <<< "${SQLANCER_MAIN_ARGS:-}"

java -jar target/sqlancer-2.0.0.jar \
  --enable-extra-features \
  --enable-learning \
  --num-threads "${THREADS}" \
  --num-tries "${TRIES}" \
  --num-queries "${QUERIES}" \
  --max-generated-databases "${MAX_DBS}" \
  --random-seed "${SEED}" \
  --print-progress-information false \
  "${MAIN_ARGS[@]}" \
  general \
  --database-engine "${DBMS}" \
  --oracle "${ORACLE}" \
  --enable-direct-validation true \
  --learning-interval-seconds "${LEARNING_INTERVAL}" \
  "$@"
