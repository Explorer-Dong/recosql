"""Isolated Docker adapters for the five DBMSs in the RecoSQL evaluation scope."""

from __future__ import annotations

import csv
import io
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from contextlib import AbstractContextManager
from pathlib import Path
from typing import Any

import psycopg
import pymonetdb
import pymysql

from agent.config import normalize_dbms


def _run_id_label() -> list[str]:
    directory = os.getenv("RECOSQL_RUN_DIR")
    return ["--label", f"recosql.run_id={Path(directory).name}"] if directory else []


def _docker(args: list[str], timeout: float = 30) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout, check=False)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or f"docker {args[0]} failed")
    return result


def _mapped_port(container: str, port: int) -> int:
    output = _docker(["port", container, f"{port}/tcp"]).stdout.strip().splitlines()[0]
    return int(output.rsplit(":", 1)[1])


class EngineSession(AbstractContextManager["EngineSession"]):
    """One clean DBMS container and one logical client session."""

    def __init__(self, dbms: str, image: str, timeout: float) -> None:
        self.dbms = normalize_dbms(dbms)
        self.image = image
        self.timeout = timeout
        self.container = f"recosql-{self.dbms}-{uuid.uuid4().hex[:10]}"
        self.port: int | None = None
        self.connection: Any = None
        self.started = time.monotonic()
        self.metadata: dict[str, Any] = {}
        self.cleanup: dict[str, Any] = {}
        self.duckdb_path: Path | None = None

    def __enter__(self) -> EngineSession:
        if self.dbms == "duckdb":
            root = Path(os.getenv("RECOSQL_RUN_DIR", ".")).resolve() / "runtime" / self.container
            root.mkdir(parents=True, exist_ok=True)
            self.duckdb_path = root / "recosql.duckdb"
            self._wait_ready()
            self.metadata = {
                "container_id": None,
                "image": self.image,
                "image_digest": _docker(["image", "inspect", "--format", "{{.Id}}", self.image]).stdout.strip(),
                "engine_version": self._version(),
                "engine_version_source": "image_tag" if self.dbms == "monetdb" else "engine_query",
                "readiness_time_seconds": round(time.monotonic() - self.started, 3),
            }
            return self
        args = ["run", "--detach", "--rm", "--name", self.container, *_run_id_label()]
        if self.dbms == "cratedb":
            args += [
                "--publish",
                "127.0.0.1::4200",
                "--env",
                "CRATE_HEAP_SIZE=512m",
                self.image,
                "crate",
                "-Cdiscovery.type=single-node",
                "-Cnetwork.host=0.0.0.0",
                "-Cpsql.enabled=false",
            ]
        elif self.dbms == "cockroachdb":
            args += [
                "--publish",
                "127.0.0.1::26257",
                self.image,
                "start-single-node",
                "--insecure",
                "--store=type=mem,size=1GiB",
                "--cache=128MiB",
                "--max-sql-memory=128MiB",
            ]
        elif self.dbms == "monetdb":
            args += [
                "--publish",
                "127.0.0.1::50000",
                "--env",
                "MDB_CREATE_DBS=monetdb",
                "--env",
                "MDB_DB_ADMIN_PASS=monetdb",
                self.image,
            ]
        elif self.dbms == "mysql":
            args += [
                "--publish",
                "127.0.0.1::3306",
                "--env",
                "MYSQL_ROOT_PASSWORD=local-repro-only",
                "--env",
                "MYSQL_DATABASE=test",
                self.image,
            ]
        elif self.dbms == "mariadb":
            args += [
                "--publish",
                "127.0.0.1::3306",
                "--env",
                "MARIADB_ROOT_PASSWORD=local-repro-only",
                "--env",
                "MARIADB_DATABASE=test",
                self.image,
            ]
        else:
            args += [
                "--publish",
                "127.0.0.1::4000",
                self.image,
                "--store=unistore",
                "--path=/tmp/tidb",
            ]
        _docker(args, self.timeout)
        try:
            port = {
                "cratedb": 4200,
                "cockroachdb": 26257,
                "monetdb": 50000,
                "tidb": 4000,
                "mysql": 3306,
                "mariadb": 3306,
            }.get(self.dbms)
            self.port = _mapped_port(self.container, port) if port else None
            self._wait_ready()
            self.metadata = {
                "container_id": self.container,
                "image": self.image,
                "image_digest": _docker(["image", "inspect", "--format", "{{.Id}}", self.image]).stdout.strip(),
                "engine_version": self._version(),
                "engine_version_source": "image_tag" if self.dbms == "monetdb" else "engine_query",
                "readiness_time_seconds": round(time.monotonic() - self.started, 3),
            }
            return self
        except BaseException:
            self.__exit__(None, None, None)
            raise

    def __exit__(self, _type: Any, _value: Any, _traceback: Any) -> None:
        if self.connection is not None:
            try:
                self.connection.close()
            except Exception:
                pass
        if self.dbms == "duckdb":
            self.cleanup = {"cleanup_status": "removed", "container": None}
            return
        try:
            result = subprocess.run(
                ["docker", "rm", "--force", self.container], capture_output=True, text=True, timeout=15, check=False
            )
            if result.returncode and "No such container" not in result.stderr:
                self.cleanup = {"cleanup_status": "failed", "cleanup_error": result.stderr.strip()}
            else:
                self.cleanup = {"cleanup_status": "removed"}
        except (OSError, subprocess.TimeoutExpired) as exc:
            self.cleanup = {"cleanup_status": "failed", "cleanup_error": str(exc)}

    def reconnect(self) -> None:
        """Open a new client connection to the current container and database."""
        if self.connection is not None:
            self.connection.close()
            self.connection = None
        self._wait_ready()

    def commit(self) -> None:
        """Commit the current client transaction when the adapter has a connection."""
        if self.connection is None:
            raise RuntimeError(f"{self.dbms} does not expose a persistent client connection.")
        self.connection.commit()

    def rollback(self) -> None:
        """Clear a failed client transaction without restarting the DBMS container."""
        if self.connection is None:
            raise RuntimeError(f"{self.dbms} does not expose a persistent client connection.")
        self.connection.rollback()

    def _wait_ready(self) -> None:
        deadline = time.monotonic() + self.timeout
        last_error = "not ready"
        while time.monotonic() < deadline:
            try:
                if self.dbms == "cratedb":
                    self._crate("SELECT 1")
                elif self.dbms == "cockroachdb":
                    self.connection = psycopg.connect(
                        host="127.0.0.1", port=self.port, user="root", dbname="defaultdb", autocommit=True
                    )
                elif self.dbms == "duckdb":
                    self.execute("SELECT 1")
                elif self.dbms == "monetdb":
                    self.connection = pymonetdb.connect(
                        hostname="127.0.0.1", port=self.port, username="monetdb", password="monetdb", database="monetdb"
                    )
                    self.connection.autocommit = True
                else:
                    self.connection = pymysql.connect(
                        host="127.0.0.1",
                        port=self.port,
                        user="root",
                        password="local-repro-only" if self.dbms in {"mysql", "mariadb"} else "",
                        database="test",
                        autocommit=True,
                    )
                return
            except Exception as exc:
                last_error = str(exc)
                if self.connection is not None:
                    try:
                        self.connection.close()
                    except Exception:
                        pass
                    self.connection = None
                time.sleep(0.2)
        raise TimeoutError(f"{self.dbms} did not become ready: {last_error}")

    def _version(self) -> str:
        if self.dbms == "cratedb":
            rows = self._crate("SELECT version['number'] FROM sys.nodes LIMIT 1")
        elif self.dbms == "duckdb":
            rows = self.execute("SELECT version()")
        elif self.dbms == "tidb":
            rows = self.execute("SELECT tidb_version()")
        elif self.dbms == "monetdb":
            return self.image.split(":", 1)[-1]
        else:
            rows = self.execute("SELECT version()")
        return str(rows[0][0]) if rows else "unknown"

    def _crate(self, sql: str) -> list[list[Any]]:
        request = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/_sql",
            data=json.dumps({"stmt": sql}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                payload = json.load(response)
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode(errors="replace")
            raise RuntimeError(f"CrateDB SQL failed: {detail}") from exc
        return payload.get("rows", [])

    def execute(self, sql: str, translate_branches: bool = True, require_resultset: bool = False) -> list[list[Any]]:
        sql = _dialect_sql(self.dbms, sql, translate_branches)
        if self.dbms == "cratedb":
            rows = self._crate(sql)
            # CrateDB applies writes asynchronously; refresh the modified table
            # before a later statement reads it through a separate HTTP request.
            table = _crate_written_table(sql)
            if table:
                self._crate(f"REFRESH TABLE {table}")
            return rows
        if self.dbms == "duckdb":
            if self.duckdb_path is None:
                raise RuntimeError("DuckDB workspace is not initialized.")
            name = f"{self.container}-{uuid.uuid4().hex[:6]}"
            result = subprocess.run(
                [
                    "docker",
                    "run",
                    "--rm",
                    "--name",
                    name,
                    *_run_id_label(),
                    "--volume",
                    f"{self.duckdb_path.parent}:/work",
                    self.image,
                    "/duckdb",
                    "/work/recosql.duckdb",
                    "-csv",
                    "-noheader",
                    "-c",
                    sql,
                ],
                capture_output=True,
                text=True,
                timeout=self.timeout,
                check=False,
            )
            if result.returncode:
                raise RuntimeError(result.stderr.strip() or f"DuckDB CLI exited with {result.returncode}.")
            return list(csv.reader(io.StringIO(result.stdout)))
        cursor = self.connection.cursor()
        try:
            cursor.execute(sql)
            if require_resultset and cursor.description is None:
                raise RuntimeError("query didn't result in a resultset")
            return [list(row) for row in cursor.fetchall()] if cursor.description else []
        finally:
            cursor.close()

    def execute_duckdb_script(self, script: str) -> list[list[str]]:
        """Run multiple statements in one DuckDB CLI container and return CSV rows."""
        if self.dbms != "duckdb" or self.duckdb_path is None:
            raise RuntimeError("A DuckDB workspace is required to execute a DuckDB script.")
        result = subprocess.run(
            [
                "docker",
                "run",
                "--rm",
                "--interactive",
                "--name",
                f"{self.container}-{uuid.uuid4().hex[:6]}",
                *_run_id_label(),
                "--volume",
                f"{self.duckdb_path.parent}:/work",
                self.image,
                "/duckdb",
                "/work/recosql.duckdb",
                "-csv",
                "-noheader",
            ],
            input=script,
            capture_output=True,
            text=True,
            timeout=self.timeout,
            check=False,
        )
        if result.returncode:
            raise RuntimeError(result.stderr.strip() or f"DuckDB CLI script exited with {result.returncode}.")
        return list(csv.reader(io.StringIO(result.stdout)))

    def begin_snapshot(self) -> None:
        # Single-statement DuckDB adapter calls use fresh CLI processes, while
        # long campaigns batch many statements into one process. CrateDB has no
        # multi-statement transactions and MonetDB keeps an implicit client
        # transaction. Each probe is private and has no concurrent writers.
        if self.dbms in {"cratedb", "duckdb", "monetdb"}:
            return
        if self.dbms == "cockroachdb":
            statement = "BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ"
        else:
            statement = "BEGIN"
        self.execute(statement)

    def finish_snapshot(self) -> None:
        if self.dbms not in {"cratedb", "duckdb", "monetdb"}:
            self.execute("COMMIT")

    def abort_snapshot(self) -> None:
        """Leave a snapshot whose branch raised an error without committing partial state.

        MonetDB wraps each statement in an implicit transaction, so one rejected branch aborts the
        whole client session and every later statement fails until it is rolled back.
        """
        if self.dbms in {"cratedb", "duckdb"}:
            return
        self.execute("ROLLBACK")


def cleanup_run_containers(run_id: str) -> dict[str, Any]:
    """Remove only probes carrying this run's label."""
    try:
        result = _docker(["ps", "-aq", "--filter", f"label=recosql.run_id={run_id}"], 15)
        containers = result.stdout.split()
        if containers:
            _docker(["rm", "--force", *containers], 15)
        return {"status": "removed", "containers": containers}
    except Exception as exc:
        return {"status": "failed", "error": str(exc)}


def _dialect_sql(dbms: str, sql: str, translate_branches: bool = True) -> str:
    """Render the three TLP truth branches for dialects without IS UNKNOWN."""
    if dbms == "tidb":
        # pglast normalizes DECIMAL to PostgreSQL's NUMERIC spelling; TiDB
        # accepts the equivalent MySQL DECIMAL type name.
        sql = re.sub(r"\bNUMERIC\b", "DECIMAL", sql, flags=re.IGNORECASE)
    if dbms not in {"cratedb", "monetdb"} or not translate_branches:
        return sql
    upper = sql.upper()
    where = upper.rfind(" WHERE ")
    if where < 0:
        return sql
    prefix, predicate = sql[: where + 7], sql[where + 7 :]
    suffix = predicate.rstrip().removesuffix(";")
    tail = ";" if predicate.rstrip().endswith(";") else ""
    upper_suffix = suffix.upper()
    for truth in ("TRUE", "FALSE", "UNKNOWN"):
        marker = f" IS {truth}"
        if upper_suffix.endswith(marker):
            expression = suffix[: -len(marker)].strip()
            if truth == "TRUE":
                return prefix + expression + tail
            if truth == "FALSE":
                return prefix + f"NOT ({expression})" + tail
            return prefix + f"({expression}) IS NULL" + tail
    return sql


def _crate_written_table(sql: str) -> str | None:
    """Find the single target table in common CrateDB write statements."""
    match = re.match(
        r"\s*(?:INSERT\s+INTO|UPDATE|DELETE\s+FROM)\s+"
        r"((?:\"(?:\"\"|[^\"])+\"|[\w$]+)"
        r"(?:\.(?:\"(?:\"\"|[^\"])+\"|[\w$]+))?)",
        sql,
        flags=re.IGNORECASE,
    )
    return match.group(1) if match else None
