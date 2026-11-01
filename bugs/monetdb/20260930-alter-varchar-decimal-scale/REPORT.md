# ALTER from VARCHAR to DECIMAL changes scale or rejects castable input

**Status:** Reported as [#8037](https://github.com/MonetDB/MonetDB/issues/8037).

## Summary

In-place conversion from VARCHAR to DECIMAL(10,4) differs from the documented cast-like conversion.

## Observed Result

The value `7` is stored with an incorrect scale, and a fractional string accepted by CAST is rejected by ALTER.

## Expected Result

ALTER preserves the cast-equivalent decimal value and accepts values that the corresponding CAST accepts.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20260930-alter-varchar-decimal-scale-$$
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
CREATE TABLE t_integer_text (k VARCHAR(16));
INSERT INTO t_integer_text VALUES ('7');
SELECT CAST(k AS DECIMAL(10,4)) FROM t_integer_text;
ALTER TABLE t_integer_text ALTER COLUMN k DECIMAL(10,4);
SELECT k FROM t_integer_text;
SELECT data_type, numeric_precision, numeric_scale
FROM information_schema.columns
WHERE table_name = 't_integer_text' AND column_name = 'k';
CREATE TABLE t_fractional_text (k VARCHAR(16));
INSERT INTO t_fractional_text VALUES ('7.5000');
SELECT CAST(k AS DECIMAL(10,4)) FROM t_fractional_text;
ALTER TABLE t_fractional_text ALTER COLUMN k DECIMAL(10,4);
SELECT k FROM t_fractional_text;
SELECT data_type, numeric_precision, numeric_scale
FROM information_schema.columns
WHERE table_name = 't_fractional_text' AND column_name = 'k';
SQL
```
