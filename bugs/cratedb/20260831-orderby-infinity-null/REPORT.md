# `ORDER BY` returns `Infinity` as `NULL`

**Status:** Reported as [#20107](https://github.com/crate/crate/issues/20107).

## Summary

Sorting a `REAL` or `DOUBLE` value of positive infinity returns it as `NULL`.

## Observed Result

The ordered query displays `NULL` for a row whose stored value is positive infinity.

## Expected Result

The query returns positive infinity as the value stored in the column.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20260831-orderby-infinity-null-$$
db=bug-repro-20260831-orderby-infinity-null-$$-db
docker network create "$network" >/dev/null
cleanup() { docker rm -f "$db" >/dev/null 2>&1 || true; docker network rm "$network" >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker run -d --name "$db" --network "$network" --network-alias db --memory=1g \
  -e CRATE_HEAP_SIZE=512m crate:6.4.3 crate \
  -Cdiscovery.type=single-node -Cnetwork.host=0.0.0.0 -Cpsql.enabled=false >/dev/null
docker run --rm -i --network "$network" python:3.13-slim-bookworm python - <<'PY'
import json
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

url = "http://db:4200/_sql"
sql = r"""
CREATE TABLE m(c0 REAL);
INSERT INTO m VALUES (CAST('Infinity' AS REAL));
REFRESH TABLE m;
SELECT c0 FROM m;
SELECT c0 FROM m ORDER BY c0;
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
