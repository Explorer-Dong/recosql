# `WHERE NOT (x AND y) OR z` drops qualifying rows

**Status:** Archive of the already filed [#8041](https://github.com/MonetDB/MonetDB/issues/8041).

## Summary

The Boolean predicate returns TRUE in projection for rows that are omitted when the same predicate is used in WHERE.

## Observed Result

The result set is smaller than the rows whose projected predicate is TRUE.

## Expected Result

WHERE returns every row for which the projected predicate evaluates to TRUE.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20261007-not-and-or-where-rows-dropped-8041-$$
docker rm -f "$name" >/dev/null 2>&1 || true
docker run -d --name "$name" --memory=1g -e MDB_CREATE_DBS=monetdb -e MDB_DB_ADMIN_PASS=monetdb monetdb/monetdb:Dec2025-SP2 >/dev/null
trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
docker exec "$name" sh -c 'printf "user=monetdb\\npassword=monetdb\\n" > /tmp/bug-repro.monetdb'
ready=0
attempt=0
while [ "$attempt" -lt 180 ]; do
  if docker exec "$name" sh -c 'export DOTMONETDBFILE=/tmp/bug-repro.monetdb; mclient --quiet --host=localhost --port=50000 --database=monetdb --statement="SELECT 1"' >/dev/null 2>&1; then ready=1; break; fi
  attempt=$((attempt + 1))
  sleep 1
done
[ "$ready" -eq 1 ] || { echo 'MonetDB did not become ready' >&2; exit 1; }
docker exec -i "$name" sh -c 'export DOTMONETDBFILE=/tmp/bug-repro.monetdb; exec mclient --quiet --host=localhost --port=50000 --database=monetdb' <<'SQL' || true
CREATE TABLE m1 (a INTEGER, b INTEGER, s VARCHAR(8));
INSERT INTO m1 VALUES (1,1,'x'),(2,NULL,'y'),(NULL,3,NULL),(NULL,NULL,'z');
SELECT NOT (a = 1 AND b = 2) OR a IS NULL FROM m1;
SELECT a, b, s FROM m1 WHERE NOT (a = 1 AND b = 2) OR a IS NULL;
SQL
```
