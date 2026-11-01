#!/usr/bin/env python3
"""Minimize the CrateDB PRIMARY KEY duplicate/TLP mismatch replay.

The predicate is intentionally specific to the bug artifact:
  - database0_t1 contains duplicate PRIMARY KEY values after replay
  - the cartesian join count disagrees with the TLP partition counts

The minimizer preserves statement order and removes statements only when the
predicate still holds. It uses SQL cleanup between trials instead of recreating
the container for every candidate; the final minimized script must still be
verified on a fresh docker compose environment.
"""
import argparse
import json
import subprocess
from pathlib import Path


CLEANUP_SQL = """
DROP VIEW IF EXISTS database0_v37;
DROP VIEW IF EXISTS database0_v2;
DROP VIEW IF EXISTS database0_v0;
DROP TABLE IF EXISTS database0_t7;
DROP TABLE IF EXISTS database0_t1;
DROP TABLE IF EXISTS database0_t0;
"""

CHECK_SQL = """
REFRESH TABLE database0_t0;
REFRESH TABLE database0_t1;
SELECT c0, c1 FROM database0_t1;
SELECT COUNT(*) FROM database0_t0, database0_t1;
SELECT COUNT(*) FROM database0_t0, database0_t1 WHERE database0_t1.c0
UNION ALL SELECT COUNT(*) FROM database0_t0, database0_t1 WHERE (NOT database0_t1.c0)
UNION ALL SELECT COUNT(*) FROM database0_t0, database0_t1 WHERE ((database0_t1.c0) IS NULL);
"""


def split_sql(path):
    text = Path(path).read_text(encoding="utf-8")
    statements = []
    for chunk in text.split(";"):
        stmt = chunk.strip()
        if stmt:
            statements.append(stmt + ";")
    return statements


def run_crash(container, sql, timeout):
    try:
        completed = subprocess.run(
            ["docker", "exec", "-i", container, "crash", "--format", "json"],
            input=sql,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=timeout,
            check=False,
        )
        return completed.stdout
    except subprocess.TimeoutExpired as exc:
        partial = exc.stdout or ""
        if isinstance(partial, bytes):
            partial = partial.decode("utf-8", errors="replace")
        return partial + f"\nTIMEOUT after {timeout}s\n"


def predicate_holds(output):
    arrays = extract_json_arrays(output)
    if len(arrays) < 3:
        return False
    rows = arrays[-3]
    total_rows = arrays[-2]
    tlp_rows = arrays[-1]
    normalized_rows = [json.dumps(row, sort_keys=True, ensure_ascii=False) for row in rows]
    row_counts = {}
    for row in normalized_rows:
        row_counts[row] = row_counts.get(row, 0) + 1
    has_duplicate_pk = any(
        count > 1
        for row, count in row_counts.items()
        if '"c0": true' in row
    )
    totals = extract_count_values(total_rows)
    partitions = extract_count_values(tlp_rows)
    return bool(has_duplicate_pk and totals and len(partitions) >= 3 and totals[-1] != sum(partitions[-3:]))


def extract_json_arrays(output):
    decoder = json.JSONDecoder()
    arrays = []
    index = 0
    while index < len(output):
        start = output.find("[", index)
        if start == -1:
            break
        try:
            value, end = decoder.raw_decode(output[start:])
        except json.JSONDecodeError:
            index = start + 1
            continue
        if isinstance(value, list):
            arrays.append(value)
        index = start + end
    return arrays


def extract_count_values(rows):
    values = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        for key in ("count", "count(*)"):
            value = row.get(key)
            if isinstance(value, int):
                values.append(value)
    return values


def write_sql(path, statements):
    Path(path).write_text("\n".join(statements) + "\n", encoding="utf-8")


def test_candidate(container, statements, output_dir, trial, timeout):
    sql = CLEANUP_SQL + "\n" + "\n".join(statements) + "\n" + CHECK_SQL
    output = run_crash(container, sql, timeout)
    ok = predicate_holds(output)
    if output_dir:
        Path(output_dir).mkdir(parents=True, exist_ok=True)
        suffix = "pass" if ok else "fail"
        Path(output_dir, f"trial-{trial:04d}-{suffix}.txt").write_text(output, encoding="utf-8")
    return ok


def ddmin(container, statements, output, output_dir=None, timeout=20):
    if not test_candidate(container, statements, output_dir, 0, timeout):
        raise SystemExit("original replay does not satisfy the bug predicate in the current container")
    current = list(statements)
    write_sql(output + ".tmp", current)
    trial = 1
    n = 2
    while len(current) >= 2:
        chunk_size = (len(current) + n - 1) // n
        changed = False
        for start in range(0, len(current), chunk_size):
            candidate = current[:start] + current[start + chunk_size:]
            if not candidate:
                continue
            print(f"trial={trial} size={len(candidate)} removed={len(current) - len(candidate)}")
            if test_candidate(container, candidate, output_dir, trial, timeout):
                current = candidate
                write_sql(output + ".tmp", current)
                n = max(n - 1, 2)
                changed = True
                trial += 1
                break
            trial += 1
        if not changed:
            if n >= len(current):
                break
            n = min(len(current), n * 2)
    return current


def greedy_pass(container, statements, output, output_dir=None, timeout=20):
    current = list(statements)
    trial = 10_000
    index = 0
    while index < len(current):
        candidate = current[:index] + current[index + 1:]
        print(f"greedy_trial={trial} size={len(candidate)} remove_index={index + 1}")
        if candidate and test_candidate(container, candidate, output_dir, trial, timeout):
            current = candidate
            write_sql(output + ".tmp", current)
        else:
            index += 1
        trial += 1
    return current


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("input")
    parser.add_argument("--container", default="evo-shqvel-crate")
    parser.add_argument("--output", required=True)
    parser.add_argument("--trial-dir")
    parser.add_argument("--skip-greedy", action="store_true")
    parser.add_argument("--timeout", type=int, default=20)
    args = parser.parse_args()

    statements = split_sql(args.input)
    print(f"input_statements={len(statements)}")
    minimized = ddmin(args.container, statements, args.output, args.trial_dir, args.timeout)
    if not args.skip_greedy:
        minimized = greedy_pass(args.container, minimized, args.output, args.trial_dir, args.timeout)
    write_sql(args.output, minimized)
    print(f"output_statements={len(minimized)}")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
