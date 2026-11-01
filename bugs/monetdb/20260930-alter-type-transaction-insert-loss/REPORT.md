# An inserted row disappears after a transaction commits an ALTER

**Status:** Reported as [#8036](https://github.com/MonetDB/MonetDB/issues/8036).

## Summary

A row inserted after an in-transaction column type change is visible before commit but missing from a new connection afterward.

## Observed Result

The transaction sees one row; after commit and reconnect, the table contains no row.

## Expected Result

A successful insert remains visible after the transaction commits.

## Reproduction

The command runs the transaction on one connection, closes it, checks from a fresh connection, and removes the container afterward.

```sh
set -eu
name=bug-repro-20260930-alter-type-transaction-insert-loss-$$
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
# Connection A: run the transaction and close this client.
docker exec -i "$name" sh -c 'export DOTMONETDBFILE=/tmp/bug-repro.monetdb; exec mclient --quiet --host=localhost --port=50000 --database=monetdb' <<'SQL' || true
CREATE TABLE t(x INTEGER);
START TRANSACTION;
ALTER TABLE t ALTER COLUMN x BIGINT;
INSERT INTO t VALUES(2);
SELECT COUNT(*) FROM t;
COMMIT;
SQL
# Connection B: read the committed row from a fresh client connection.
docker exec -i "$name" sh -c 'export DOTMONETDBFILE=/tmp/bug-repro.monetdb; exec mclient --quiet --host=localhost --port=50000 --database=monetdb' <<'SQL' || true
SELECT COUNT(*) FROM t;
SQL
```
