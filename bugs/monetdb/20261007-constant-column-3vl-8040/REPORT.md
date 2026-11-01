# `FALSE AND` a Boolean column returns TRUE in a projection

**Status:** Archive of the already filed [#8040](https://github.com/MonetDB/MonetDB/issues/8040).

## Summary

On recorded affected versions, projecting `FALSE AND c4` returns TRUE when `c4` is TRUE.

## Observed Result

`FALSE AND TRUE` and `NULL AND TRUE` are reported as TRUE for affected rows.

## Expected Result

`FALSE AND TRUE` evaluates to FALSE, and `NULL AND TRUE` evaluates to NULL under SQL three-valued logic.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20261007-constant-column-3vl-8040-$$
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
CREATE TABLE mt (id INT, c4 BOOLEAN);
INSERT INTO mt VALUES (1, TRUE), (2, FALSE), (3, NULL);
SELECT c4, FALSE AND c4, NULL AND c4, TRUE AND c4 FROM mt ORDER BY id;
SQL
```
