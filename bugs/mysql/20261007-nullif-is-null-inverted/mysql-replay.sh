#!/bin/sh
set -u

admin_client=mysqladmin
sql_client=mysql
if ! command -v "$admin_client" >/dev/null 2>&1; then
  admin_client=mariadb-admin
fi
if ! command -v "$sql_client" >/dev/null 2>&1; then
  sql_client=mariadb
fi

ready=0
attempt=0
while [ "$attempt" -lt 180 ]; do
  if "$admin_client" ping --silent --host=db --user=root >/dev/null 2>&1; then
    ready=1
    break
  fi
  attempt=$((attempt + 1))
  sleep 1
done
if [ "$ready" -ne 1 ]; then
  echo 'MySQL did not become ready at db:3306' >&2
  exit 1
fi

status=0
sql_files=${SQL_FILES:-${SQL_FILE:-minimal.sql}}
for sql_file in $sql_files; do
  printf '\n===== MySQL replay: %s =====\n' "$sql_file"
  if [ ! -f "/case/$sql_file" ]; then
    echo "SQL file not found: /case/$sql_file" >&2
    status=1
    continue
  fi
  "$sql_client" --protocol=tcp --host=db --user=root --database="${MYSQL_DATABASE:-test}" \
    < "/case/$sql_file" || status=$?
done
exit "$status"
