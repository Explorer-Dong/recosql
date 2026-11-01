# NULL-safe equality on a UNIQUE key omits NULL matches

**Status:** Unreported MySQL candidate, reproduced on 8.0.45. The same symptom is known on MariaDB as [MDEV-41347](https://jira.mariadb.org/browse/MDEV-41347).

## Summary

With several NULL values in a nullable UNIQUE key, `<=>` against a non-literal expression that evaluates to NULL returns only one matching row.

## Observed Result

On the recorded MySQL 8.0.45 image, expression queries return one row; literal-NULL and `IGNORE INDEX` controls return all three.

## Expected Result

Each NULL-safe equality query returns all three rows whose indexed value is NULL.

## Reproduction

The command starts the pinned database image, executes the SQL in its bundled client, and removes the container afterward.

```sh
set -eu
name=bug-repro-20261007-nullsafe-equal-expression-unique-index-loses-rows-$$
docker rm -f "$name" >/dev/null 2>&1 || true
docker run -d --name "$name" -e MYSQL_ROOT_PASSWORD=local-repro-only -e MYSQL_DATABASE=test mysql:8.0.45 >/dev/null
trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
ready=0
attempt=0
while [ "$attempt" -lt 180 ]; do
  if docker exec "$name" mysqladmin ping --silent --host=localhost --user=root --password=local-repro-only >/dev/null 2>&1; then ready=1; break; fi
  attempt=$((attempt + 1))
  sleep 1
done
[ "$ready" -eq 1 ] || { echo 'Database did not become ready' >&2; exit 1; }
docker exec -i "$name" mysql --protocol=socket --user=root --password=local-repro-only test <<'SQL'
CREATE TABLE t (c0 INT NOT NULL, c1 INT DEFAULT NULL, UNIQUE KEY uq (c1));
INSERT INTO t VALUES (1,NULL),(2,NULL),(3,NULL);
SELECT COUNT(*) FROM t WHERE c1 <=> ((~ NULL));
SELECT COUNT(*) FROM t WHERE c1 <=> (CONCAT(NULL));
SELECT COUNT(*) FROM t WHERE c1 <=> NULL;
SELECT COUNT(*) FROM t IGNORE INDEX (uq) WHERE c1 <=> ((~ NULL));
SQL
```
