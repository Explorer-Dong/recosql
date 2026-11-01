# ORDER BY with self-LIKE and NOT returns no result set

**Status:** Archive of the already filed [#8042](https://github.com/MonetDB/MonetDB/issues/8042).

## Summary

An ordered SELECT comparing a self-LIKE expression with a negated predicate returns no result set and no error.

## Observed Result

The ordered query produces no result set, although the server remains available for later statements.

## Expected Result

The SELECT returns its rows and Boolean values, as the equivalent query without ORDER BY does.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20261007-selflike-not-orderby-no-resultset-$$
docker rm -f "$name" >/dev/null 2>&1 || true
docker run -d --name "$name" --memory=1g -e MDB_CREATE_DBS=monetdb -e MDB_DB_ADMIN_PASS=monetdb monetdb/monetdb:Dec2025-SP3 >/dev/null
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
CREATE TABLE mz (a INTEGER);
INSERT INTO mz VALUES (1),(2),(NULL);
SELECT (a LIKE a) = (NOT (a = 1)) FROM mz ORDER BY a;
SELECT (a LIKE a) = (NOT (a = 1)) FROM mz;
SQL
```
