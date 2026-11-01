# Negated self-comparison returns incorrect Boolean results

**Status:** Known duplicate of [#7981](https://github.com/MonetDB/MonetDB/issues/7981); no new report submitted.

## Summary

For a single non-NULL integer row, MonetDB evaluates `NOT (x > x)` incorrectly. Recorded affected versions are Dec2025 and Dec2025-SP3; Mar2025 returns the expected results.

## Observed Result

The projection of `NOT (x > x)` returns FALSE, and `WHERE NOT (NOT (x > x))` incorrectly returns the row.

## Expected Result

The projection should return TRUE; the double-negated WHERE predicate should select no rows.

## Reproduction

Run from the repository root. Each replay uses an isolated Compose project and removes its containers and volumes afterward.

```sh
set -eu
cd bugs/monetdb/20260928-negated-self-comparison
project=bug-repro-20260928-negated-self-comparison-$$
trap 'docker compose -p "$project" down --volumes --remove-orphans' EXIT
docker compose -p "$project" up -d db
docker compose -p "$project" run --rm repro
```

SQL: [minimal.sql](minimal.sql).
