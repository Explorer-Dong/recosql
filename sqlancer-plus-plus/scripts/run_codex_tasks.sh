#!/usr/bin/env bash
set -euo pipefail

# Execute pending SQLancer++ model tasks as separate Codex agent sessions.
# Usage: scripts/run_codex_tasks.sh [--once|--watch]
MODE="${1:---once}"
if [[ "$MODE" != "--once" && "$MODE" != "--watch" ]]; then
  echo "Usage: $0 [--once|--watch]" >&2
  exit 2
fi

PROJECT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TASK_DIR="${CODEX_TASK_DIR:-$PROJECT/codex-tasks}"
if [[ "$TASK_DIR" != /* ]]; then
  TASK_DIR="$PROJECT/$TASK_DIR"
fi
mkdir -p "$TASK_DIR"
command -v codex >/dev/null || { echo "Codex CLI is required" >&2; exit 1; }
command -v flock >/dev/null || { echo "flock is required" >&2; exit 1; }

# The lock prevents two watchers from running the same task concurrently.
exec 9>"$TASK_DIR/.runner.lock"
flock -n 9 || { echo "Another Codex task runner is active" >&2; exit 1; }
declare -A skipped_tasks=()

task_field() {
  local task="$1" key="$2"
  awk -v key="$key" '
    NR == 1 { if ($0 != "---") exit; next }
    $0 == "---" { exit }
    index($0, key ": ") == 1 { print substr($0, length(key) + 3); exit }
  ' "$task"
}

header_field() {
  local log="$1" key="$2"
  awk -v key="$key" '
    NR > 15 { exit }
    index($0, key ": ") == 1 { print substr($0, length(key) + 3); exit }
  ' "$log"
}

run_pending() {
  local task result error temp log meta status start_ms elapsed_ms observed_model observed_effort session_id
  while IFS= read -r -d '' task; do
    result="${task%.task.md}.result.txt"
    error="${task%.task.md}.error.txt"
    [[ -s "$result" ]] && continue
    [[ -e "$error" ]] && continue
    if [[ "$(task_field "$task" requested_model)" != "GPT-6 Luna" || \
          "$(task_field "$task" reasoning_effort)" != "xhigh" ]]; then
      if [[ -z "${skipped_tasks[$task]:-}" ]]; then
        echo "[codex] Skipping task without GPT-6 Luna/xhigh front matter: ${task##*/}" >&2
        skipped_tasks[$task]=1
      fi
      continue
    fi
    temp="$(mktemp "$TASK_DIR/.codex-result.XXXXXXXX")"
    log="${task%.task.md}.codex.log"
    meta="${task%.task.md}.meta.txt"
    start_ms="$(date +%s%3N)"
    echo "[codex] Starting GPT-6 Luna/xhigh sub-agent for ${task##*/}" >&2
    if timeout "${CODEX_TASK_TIMEOUT_SECONDS:-290}" \
      codex exec -m gpt-6-luna -c 'model_reasoning_effort="xhigh"' \
      --sandbox read-only --skip-git-repo-check -C "$PROJECT" \
      --output-last-message "$temp" - < "$task" > "$log" 2>&1; then
      elapsed_ms=$(( $(date +%s%3N) - start_ms ))
      if [[ -s "$temp" ]]; then
        observed_model="$(header_field "$log" model)"
        observed_effort="$(header_field "$log" 'reasoning effort')"
        session_id="$(header_field "$log" 'session id')"
        if [[ "$observed_model" != 'gpt-6-luna' || "$observed_effort" != 'xhigh' ]]; then
          rm -f "$temp"
          printf 'Codex CLI header did not verify GPT-6 Luna/xhigh\n' > "$error"
          printf 'configured_model=gpt-6-luna\nconfigured_reasoning_effort=xhigh\nobserved_model=%s\nobserved_reasoning_effort=%s\nstatus=provenance_mismatch\nelapsed_ms=%s\n' \
            "${observed_model:-unknown}" "${observed_effort:-unknown}" "$elapsed_ms" > "$meta"
          echo "[codex] Unverified model provenance for ${task##*/}; see $log" >&2
          continue
        fi
        printf 'configured_model=gpt-6-luna\nconfigured_reasoning_effort=xhigh\nobserved_model=%s\nobserved_reasoning_effort=%s\ncli_session_id=%s\nprovenance_source=codex_cli_header\nstatus=completed\nelapsed_ms=%s\n' \
          "$observed_model" "$observed_effort" "${session_id:-unknown}" "$elapsed_ms" > "$meta"
        mv "$temp" "$result"
        echo "[codex] Completed ${result##*/}" >&2
      else
        rm -f "$temp"
        printf 'empty_response\n' > "$error"
        printf 'configured_model=gpt-6-luna\nconfigured_reasoning_effort=xhigh\nobserved_model=unknown\nobserved_reasoning_effort=unknown\nstatus=empty_response\nelapsed_ms=%s\n' "$elapsed_ms" > "$meta"
        echo "[codex] Empty response; see $log" >&2
      fi
    else
      status=$?
      elapsed_ms=$(( $(date +%s%3N) - start_ms ))
      rm -f "$temp"
      printf 'exit_status=%s\n' "$status" > "$error"
      printf 'configured_model=gpt-6-luna\nconfigured_reasoning_effort=xhigh\nobserved_model=unknown\nobserved_reasoning_effort=unknown\nstatus=failed\nexit_status=%s\nelapsed_ms=%s\n' \
        "$status" "$elapsed_ms" > "$meta"
      echo "[codex] Agent failed (status $status); see $log" >&2
    fi
  done < <(find "$TASK_DIR" -maxdepth 1 -type f -name '*.task.md' -print0 | sort -z)
}

while :; do
  run_pending
  [[ "$MODE" == "--once" ]] && break
  sleep "${CODEX_TASK_POLL_SECONDS:-2}"
done
