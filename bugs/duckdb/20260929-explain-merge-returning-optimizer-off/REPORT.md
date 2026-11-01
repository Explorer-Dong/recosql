# `EXPLAIN MERGE ... RETURNING` crashes with the optimizer disabled

**Status:** Reported as [#26247](https://github.com/duckdb/duckdb/issues/26247).

## Summary

Running EXPLAIN on a MERGE ... RETURNING statement terminates DuckDB when the optimizer is disabled.

## Observed Result

The DuckDB process exits with a segmentation fault.

## Expected Result

EXPLAIN returns a plan or documented error without crashing the process.

## Reproduction

The command runs the query in the pinned DuckDB image; no database service or local files are needed.

```sh
docker run --rm -i --entrypoint /duckdb duckdb/duckdb:1.5.6 -csv <<'SQL'
PRAGMA disable_optimizer;
CREATE TABLE t(i INTEGER);
EXPLAIN MERGE INTO t
USING (SELECT 1 AS i) AS s ON t.i=s.i
WHEN MATCHED THEN DELETE
RETURNING i;
SQL
```
