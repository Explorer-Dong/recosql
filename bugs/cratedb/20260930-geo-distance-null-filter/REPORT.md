# Historical combined archive for GEO_POINT distance and NULL filtering

**Status:** Historical umbrella record for [#20309](https://github.com/crate/crate/issues/20309) and [#20310](https://github.com/crate/crate/issues/20310).

## Summary

This older directory groups two symptoms: a positive distance filter can include a NULL GEO_POINT row, and `distance(...) IS NULL` can return HTTP 500. Each has a separate dossier.

## Observed Result

The range predicate returns the NULL-point row; the unary NULL predicate returns HTTP 500.

## Expected Result

The range predicate excludes a row whose comparison is UNKNOWN; the unary NULL predicate completes without a server error.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20260930-geo-distance-null-filter-$$
db=bug-repro-20260930-geo-distance-null-filter-$$-db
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
SELECT id,p,distance(p,'POINT (0 0)'::GEO_POINT) AS d,distance(p,'POINT (0 0)'::GEO_POINT)>=120000 AS ge FROM t;
SELECT id FROM t WHERE distance(p,'POINT (0 0)'::GEO_POINT)>=120000;
SELECT id FROM t WHERE (distance(p,'POINT (0 0)'::GEO_POINT)>=120000) IS TRUE;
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
