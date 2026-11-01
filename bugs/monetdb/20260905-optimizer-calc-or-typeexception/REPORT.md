# Boolean optimizer expression fails with a `calc.or` TypeException

**Status:** Reported as [#8024](https://github.com/MonetDB/MonetDB/issues/8024).

## Summary

A Boolean LIKE expression compared with a negated Boolean AND expression fails during query compilation.

## Observed Result

The optimizer raises `TypeException: calc.or undefined (bit, oid)`.

## Expected Result

The valid Boolean query compiles and returns its result without an optimizer type error.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20260905-optimizer-calc-or-typeexception-$$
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
CREATE TABLE b2(c0 BOOLEAN, c1 BOOLEAN);
INSERT INTO b2 VALUES (TRUE,FALSE),(FALSE,TRUE);
SELECT COUNT(*) FROM b2 WHERE (c0 LIKE c0) = (NOT (c0 AND c1));
SQL
```
