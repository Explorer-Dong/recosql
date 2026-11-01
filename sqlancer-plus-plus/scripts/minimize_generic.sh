#!/usr/bin/env bash
# Replay + ddmin minimization of a CrateDB oracle-mismatch experiment.
#
# Extracts executed statements from llm/database0-cur.log (dropping ones the
# DBMS rejected), replays them against a fresh compose crate instance, checks
# the TLP predicate-visibility invariant, and delta-debugs the statement list.
#
# Usage: minimize_generic.sh <experiment-dir> <out-dir>
set -euo pipefail

EXP_DIR="$(cd "$1" && pwd)"
OUT_DIR="$2"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$OUT_DIR/work"
mkdir -p "$WORK"

PSQL="docker exec -i evo-shqvel-crate crash"

reset_db() {
  (cd "$ROOT_DIR" && docker compose down -v >/dev/null 2>&1 && docker compose up -d crate >/dev/null)
  for _ in $(seq 1 60); do
    if timeout 1 bash -c "cat < /dev/null > /dev/tcp/127.0.0.1/10004" 2>/dev/null; then break; fi
    sleep 1
  done
  sleep 8
}

# statements: executed lines only (skip lines annotated with ERROR), in order
grep -vE "ERROR" "$EXP_DIR/llm/database0-cur.log" \
  | grep -E "^(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE|MERGE|REFRESH|RENAME|VACUUM|SHOW|ANALYZE|EXPLAIN|COPY|OPTIMIZE)" \
  | sed 's/;.*$/;/' | grep -v "^--" > "$WORK/all.sql"
echo "statements: $(wc -l < "$WORK/all.sql")"

run_list() { # $1 = file with statements; echoes counts after replaying them
  local f="$1"
  reset_db
  docker exec -i evo-shqvel-crate crash < "$f" >/dev/null 2>&1 || true
  local cnt_all cnt_p cnt_np cnt_null
  cnt_all=$($PSQL --format json -c "SELECT COUNT(*) AS c FROM database0_t0" 2>/dev/null | jq -r '.[0].c' 2>/dev/null || echo "ERR")
  if [[ "$cnt_all" == "ERR" ]]; then echo "NO_TABLE"; return; fi
  cnt_p=$($PSQL --format json -c "SELECT COUNT(*) AS c FROM database0_t0 WHERE CAST(c0 AS BOOLEAN)" 2>/dev/null | jq -r '.[0].c')
  cnt_np=$($PSQL --format json -c "SELECT COUNT(*) AS c FROM database0_t0 WHERE NOT CAST(c0 AS BOOLEAN)" 2>/dev/null | jq -r '.[0].c')
  cnt_null=$($PSQL --format json -c "SELECT COUNT(*) AS c FROM database0_t0 WHERE CAST(c0 AS BOOLEAN) IS NULL" 2>/dev/null | jq -r '.[0].c')
  echo "COUNTS $cnt_all $cnt_p $cnt_np $cnt_null"
}

mismatch() { # $1 = "COUNTS a p np null"
  read -r _ a p np null <<< "$1"
  [[ "$a" != "$((p + np + null))" ]]
}

full="$(run_list "$WORK/all.sql")"
echo "full replay: $full"
if ! mismatch "$full"; then
  echo "FULL SEQUENCE DOES NOT REPRODUCE (state or nondeterminism) — check manually"
  exit 3
fi
echo "$full" > "$OUT_DIR/full-counts.txt"

# --- ddmin on statement list -----------------------------------------------
cp "$WORK/all.sql" "$WORK/cur.sql"
n=2
pass=0
while true; do
  size=$(wc -l < "$WORK/cur.sql")
  (( size <= 1 )) && break
  chunk=$(( (size + n - 1) / n ))
  reduced=0
  for i in $(seq 0 $((n - 1))); do
    start=$((i * chunk + 1))
    end=$(( (i + 1) * chunk ))
    (( start > size )) && continue
    head -n $((start - 1)) "$WORK/cur.sql" > "$WORK/cand.sql"
    tail -n +$((end + 1)) "$WORK/cur.sql" >> "$WORK/cand.sql"
    if [[ $(grep -c "CREATE TABLE" "$WORK/cand.sql") -eq 0 ]]; then continue; fi
    res="$(run_list "$WORK/cand.sql")"
    echo "  try drop chunk $i (n=$n, size=$size): $res"
    if mismatch "$res"; then
      cp "$WORK/cand.sql" "$WORK/cur.sql"
      reduced=1
      pass=$((pass + 1))
      n=2
      break
    fi
  done
  if [[ $reduced -eq 0 ]]; then
    if [[ $n -ge $size ]]; then break; fi
    n=$((n * 2))
    (( n > size )) && n=$size
  fi
done

echo "=== minimized to $(wc -l < "$WORK/cur.sql") statements after $pass passes ==="
cp "$WORK/cur.sql" "$OUT_DIR/minimized.sql"
final="$(run_list "$WORK/cur.sql")"
echo "minimized replay: $final" | tee "$OUT_DIR/minimized-counts.txt"
cat "$WORK/cur.sql"
