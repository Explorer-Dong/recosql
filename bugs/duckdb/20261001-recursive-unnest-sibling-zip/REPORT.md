# Recursive UNNEST misaligns a sibling list

**Status:** Reported as [#26323](https://github.com/duckdb/duckdb/issues/26323); the current public Bug list classifies it as **Not a bug**. This report preserves the original diagnostic observation.

## Summary

Two UNNEST expressions in one SELECT return misaligned rows when one recursively expands a nested list.

## Observed Result

The minimal query returns six rows, reusing sibling-list values across recursion levels.

## Expected Result

The lists align by position and the query returns three rows.

## Reproduction

The command runs the query in the pinned DuckDB image; no database service or local files are needed.

```sh
docker run --rm -i --entrypoint /duckdb duckdb/duckdb:1.5.6 -csv <<'SQL'
SELECT
  unnest([[1, 2], [3]], recursive := true) AS x,
  unnest([10, 11, 12]) AS y;
SQL
```
