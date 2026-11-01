# ALTER from DATE to TIMESTAMP changes a stored value

**Status:** Reported as [#8035](https://github.com/MonetDB/MonetDB/issues/8035).

## Summary

Altering a DATE column to TIMESTAMP succeeds but changes the existing date value.

## Observed Result

The row containing `2024-02-29` becomes a different timestamp after ALTER.

## Expected Result

The existing date is preserved as midnight on `2024-02-29`.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20260929-alter-date-timestamp-corruption-$$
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
CREATE TABLE t (d DATE);
INSERT INTO t VALUES (DATE '2024-02-29');
SELECT CAST(d AS TIMESTAMP) FROM t;
ALTER TABLE t ALTER COLUMN d TIMESTAMP;
SELECT CAST(d AS VARCHAR(40)) FROM t;
SQL
```
