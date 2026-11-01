# Boolean primary-key defaults are invisible to predicates and can admit duplicates

**Status:** Reported as [#20105](https://github.com/crate/crate/issues/20105) and [#20106](https://github.com/crate/crate/issues/20106).

## Summary

A row inserted with a defaulted Boolean primary key is missed by predicates such as `WHERE c0 = TRUE`; a later insert of the same key may also be accepted.

## Observed Result

The defaulted row is absent from the predicate result, and the duplicate-key insert is accepted on affected versions.

## Expected Result

The predicate returns the defaulted row, and a duplicate primary-key insert raises an error.

## Reproduction

The command starts a single-node CrateDB container, submits the SQL through the HTTP SQL API, prints each response, and removes the container afterward.

```sh
set -eu
network=bug-repro-20260829-boolean-pk-default-true-$$
db=bug-repro-20260829-boolean-pk-default-true-$$-db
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
CREATE TABLE mini2 (c0 BOOLEAN DEFAULT TRUE, c1 VARCHAR(500), PRIMARY KEY(c0)) WITH (number_of_replicas = 0);
INSERT INTO mini2 (c1) VALUES ('');
REFRESH TABLE mini2;
SELECT COUNT(*) AS total FROM mini2;
SELECT COUNT(*) AS bare FROM mini2 WHERE c0;
SELECT COUNT(*) AS eq FROM mini2 WHERE c0 = TRUE;
SELECT COUNT(*) AS is_true FROM mini2 WHERE c0 IS TRUE;

CREATE TABLE chain (c0 BOOLEAN DEFAULT TRUE, c1 VARCHAR(500), PRIMARY KEY(c0)) WITH (number_of_replicas = 0);
INSERT INTO chain (c1) VALUES ('default-row');
REFRESH TABLE chain;
INSERT INTO chain (c0, c1) VALUES (TRUE, 'explicit-row');
REFRESH TABLE chain;
SELECT c0, c1 FROM chain;
SELECT COUNT(*) AS total FROM chain;
SELECT COUNT(*) AS visible FROM chain WHERE c0;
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
