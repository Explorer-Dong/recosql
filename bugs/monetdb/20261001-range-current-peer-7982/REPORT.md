# RANGE CURRENT ROW ignores peer rows

**Status:** Known duplicate of [#7982](https://github.com/MonetDB/MonetDB/issues/7982); no new report submitted.

## Summary

On MonetDB Dec2025-SP3, `RANGE BETWEEN CURRENT ROW AND CURRENT ROW` returns singleton frames for rows sharing a partition and ORDER BY key.

## Observed Result

`COUNT(*)` is 1 for every row. In the `ordv=2` peer group, one SUM is NULL.

## Expected Result

Every equal-key peer belongs to the frame. The `ordv=2` rows should each have `COUNT(*)=2` and `SUM(val)=20`.

## Reproduction

Run from the repository root. Each replay uses an isolated Compose project and removes its containers and volumes afterward.

```sh
set -eu
cd bugs/monetdb/20261001-range-current-peer-7982
project=bug-repro-20261001-range-current-peer-7982-$$
trap 'docker compose -p "$project" down --volumes --remove-orphans' EXIT
docker compose -p "$project" up -d db
docker compose -p "$project" run --rm repro
```

SQL: [W03-range-current-peer.sql](W03-range-current-peer.sql), [dataset.sql](dataset.sql).
