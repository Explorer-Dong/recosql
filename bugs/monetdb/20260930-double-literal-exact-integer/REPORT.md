# A decimal-point literal converts to the wrong BIGINT after a DOUBLE cast

**Status:** Reported as [#8038](https://github.com/MonetDB/MonetDB/issues/8038).

## Summary

The decimal-point literal `9007199254740991.0` converts to an adjacent integer after casts through DOUBLE.

## Observed Result

The decimal-point form produces `9007199254740990`; the integer-literal control produces `9007199254740991`.

## Expected Result

Equivalent literals preserve the represented integer value through the documented casts.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20260930-double-literal-exact-integer-$$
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
SELECT
  CAST(CAST(9007199254740991.0 AS DOUBLE) AS BIGINT) AS from_decimal_literal,
  CAST(CAST(9007199254740991 AS DOUBLE) AS BIGINT) AS from_integer_literal;
SQL
```
