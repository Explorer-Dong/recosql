# GROUPS CURRENT ROW ignores peer rows

**Status:** Related diagnostic archived with [#7982](https://github.com/MonetDB/MonetDB/issues/7982). Its internal root-cause relationship to the RANGE issue is unconfirmed; it is not separately reported or counted as a new bug.

## Summary

On MonetDB Dec2025-SP3, `GROUPS BETWEEN CURRENT ROW AND CURRENT ROW` returns the current physical row instead of the entire equal-key peer group.

## Observed Result

`COUNT(*)` is 1, including groups with two or three equal-key peers.

## Expected Result

The frame contains all equal-key peers in the partition, so its count should equal the peer-group size.

## Reproduction

Run from the repository root. Each replay uses an isolated Compose project and removes its containers and volumes afterward.

```sh
set -eu
cd bugs/monetdb/20261001-groups-current-peer-7982
project=bug-repro-20261001-groups-current-peer-7982-$$
trap 'docker compose -p "$project" down --volumes --remove-orphans' EXIT
docker compose -p "$project" up -d db
docker compose -p "$project" run --rm repro
```

SQL: [repro-groups.sql](repro-groups.sql).
