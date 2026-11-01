#!/bin/sh
set -u

printf 'user=monetdb\npassword=monetdb\n' > /tmp/bug-replay.monetdb
export DOTMONETDBFILE=/tmp/bug-replay.monetdb

ready=0
attempt=0
while [ "$attempt" -lt 180 ]; do
  if mclient --quiet --host=db --port=50000 --database=monetdb \
      --format=csv --statement='SELECT 1' >/dev/null 2>&1; then
    ready=1
    break
  fi
  attempt=$((attempt + 1))
  sleep 1
done
if [ "$ready" -ne 1 ]; then
  echo 'MonetDB did not become ready at db:50000' >&2
  exit 1
fi

status=0
sql_files=${SQL_FILES:-${SQL_FILE:-minimal.sql}}
for sql_file in $sql_files; do
  printf '\n===== MonetDB replay: %s =====\n' "$sql_file"
  if [ ! -f "/case/$sql_file" ]; then
    echo "SQL file not found: /case/$sql_file" >&2
    status=1
    continue
  fi
  mclient --quiet --host=db --port=50000 --database=monetdb \
    --format=sql < "/case/$sql_file" || status=$?
done
exit "$status"
