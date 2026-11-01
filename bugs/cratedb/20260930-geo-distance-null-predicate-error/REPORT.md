# `distance(...) IS NULL` returns HTTP 500

**Status:** Reported as [#20309](https://github.com/crate/crate/issues/20309). The dossier records that PR [#20322](https://github.com/crate/crate/pull/20322) was merged.

## Summary

Using `IS NULL` or `IS NOT NULL` on a `distance` expression over a GEO_POINT column can make the SQL endpoint return HTTP 500.

## Observed Result

The predicate request fails with HTTP 500.

## Expected Result

The predicate returns matching rows without a server error.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20260930-geo-distance-null-predicate-error-$$
db=bug-repro-20260930-geo-distance-null-predicate-error-$$-db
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
CREATE TABLE t(id INTEGER PRIMARY KEY, p GEO_POINT) WITH (number_of_replicas = 0);
INSERT INTO t(id,p) VALUES (9,NULL);
REFRESH TABLE t;
SELECT id FROM t WHERE distance(p,'POINT (0 0)'::GEO_POINT) IS NULL;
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
