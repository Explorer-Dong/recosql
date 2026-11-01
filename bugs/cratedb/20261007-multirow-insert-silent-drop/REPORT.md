# Multi-row INSERT silently drops rows that fail validation

## Summary

A multi-row INSERT can return HTTP 200 while omitting rows that fail row-level validation; the equivalent single-row insert reports an error.

## Observed Result

The multi-row request succeeds with a reduced row count, while the single-row control fails.

## Expected Result

Row-level failures are reported clearly; a partial insert is not presented as a complete successful insert.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20261007-multirow-insert-silent-drop-$$
db=bug-repro-20261007-multirow-insert-silent-drop-$$-db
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
CREATE TABLE t (id INT, v FLOAT_VECTOR(2));
INSERT INTO t VALUES (1, [1.0, 2.0]), (2, [CAST('NaN' AS DOUBLE), 0.0]);
INSERT INTO t VALUES (2, [CAST('NaN' AS DOUBLE), 0.0]);
CREATE TABLE t2 (id INT, n INT NOT NULL);
INSERT INTO t2 VALUES (1, NULL), (2, 5);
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
