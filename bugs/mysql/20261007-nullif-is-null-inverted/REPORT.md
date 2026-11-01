# NULLIF IS NULL disagrees with projection results

**Status:** Known duplicate of [#117847](https://bugs.mysql.com/bug.php?id=117847); no new report submitted.

## Summary

On MySQL 8.0.45, the same NULLIF expression returns a non-NULL value in a projection but matches both rows under an IS NULL filter.

## Observed Result

The expression projects 1 for both rows, while its IS NULL filter returns a count of 2. Its IS TRUE filter also matches both rows.

## Expected Result

The IS NULL filter should match zero rows, consistently with the projected non-NULL values.

## Reproduction

Run from the repository root. Each replay uses an isolated Compose project and removes its containers and volumes afterward.

```sh
set -eu
cd bugs/mysql/20261007-nullif-is-null-inverted
project=bug-repro-20261007-nullif-is-null-inverted-$$
trap 'docker compose -p "$project" down --volumes --remove-orphans' EXIT
docker compose -p "$project" up -d db
docker compose -p "$project" run --rm repro
```

SQL: [minimal.sql](minimal.sql).
