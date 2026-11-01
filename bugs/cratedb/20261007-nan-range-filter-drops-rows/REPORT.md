# Range filtering omits a NaN row whose predicate evaluates to TRUE

**Status:** Reported as [#20336](https://github.com/crate/crate/issues/20336).

## Summary

A comparison with NaN evaluates to TRUE in projection, but the range filter omits that row.

## Observed Result

`WHERE x > ...` excludes the NaN row, while the `(predicate) IS TRUE` control includes it.

## Expected Result

The range filter returns the same rows for which the predicate evaluates to TRUE.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20261007-nan-range-filter-drops-rows-$$
db=bug-repro-20261007-nan-range-filter-drops-rows-$$-db
docker network create "$network" >/dev/null
cleanup() { docker rm -f "$db" >/dev/null 2>&1 || true; docker network rm "$network" >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker run -d --name "$db" --network "$network" --network-alias db --memory=1g \
  -e CRATE_HEAP_SIZE=512m crate:6.4.5 crate \
  -Cdiscovery.type=single-node -Cnetwork.host=0.0.0.0 -Cpsql.enabled=false >/dev/null
docker run --rm -i --network "$network" python:3.13-slim-bookworm python - <<'PY'
import json
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

url = "http://db:4200/_sql"
sql = r"""
CREATE TABLE t (x DOUBLE);
INSERT INTO t VALUES (CAST('NaN' AS DOUBLE)), (1e16), (1.0);
REFRESH TABLE t;
SELECT x, x > 1e15 FROM t ORDER BY 1;
SELECT COUNT(*) FROM t WHERE x > 1e15;
SELECT x FROM t WHERE x > 1e15 ORDER BY 1;
SELECT x FROM t WHERE (x > 1e15) IS TRUE ORDER BY 1;
SELECT x FROM t WHERE NOT (x > 1e15) ORDER BY 1;
SELECT x FROM t WHERE CASE WHEN x > 1e15 THEN TRUE ELSE FALSE END ORDER BY 1;
"""
deadline = time.monotonic() + 180
while True:
    try:
        with urlopen("http://db:4200/", timeout=3):
            break
    except (OSError, URLError):
        if time.monotonic() >= deadline:
            raise SystemExit("CrateDB did not become ready within 180 seconds")
        time.sleep(2)

for number, statement in enumerate((part.strip() for part in sql.split(";")), 1):
    if not statement:
        continue
    request = Request(url, data=json.dumps({"stmt": statement}).encode(),
                      headers={"Content-Type": "application/json"})
    try:
        with urlopen(request, timeout=60) as response:
            status, body = response.status, response.read().decode("utf-8", "replace")
    except HTTPError as error:
        status, body = error.code, error.read().decode("utf-8", "replace")
    print(f"\n--- statement {number} / HTTP {status} ---")
    print(statement + ";")
    print(body)
PY
```
