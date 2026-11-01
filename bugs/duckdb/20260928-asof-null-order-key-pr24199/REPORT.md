# ASOF JOIN incorrectly matches a NULL time key

**Status:** Known upstream fix in [PR #24199](https://github.com/duckdb/duckdb/pull/24199), associated with [#23933](https://github.com/duckdb/duckdb/issues/23933). The issue's original equality-key symptom differs from this time-key reproduction; the PR's regression tests cover the NULL-sensitive time condition.

## Summary

With a non-NULL equality key and a NULL time key, the physical ASOF_JOIN path incorrectly matches a right-hand row. Recorded affected Docker versions are DuckDB 1.4.5, 1.5.4, and 1.5.5.

## Observed Result

The two-row reproduction with the optimizer disabled returns one match. The default-plan reproduction with 64 normal pairs and one NULL probe returns 65 matches.

## Expected Result

`NULL >= 1` does not satisfy the join predicate. The two-row query should return zero matches, and the default-plan query should return 64.

## Reproduction

Run from the repository root. Each replay uses an isolated Compose project and removes its containers and volumes afterward.

```sh
set -eu
cd bugs/duckdb/20260928-asof-null-order-key-pr24199
project=bug-repro-20260928-asof-null-order-key-pr24199-$$
trap 'docker compose -p "$project" down --volumes --remove-orphans' EXIT
docker compose -p "$project" run --rm repro
```

SQL: [default-plan.sql](default-plan.sql), [minimal.sql](minimal.sql).
