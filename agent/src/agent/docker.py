"""Docker-backed DBMS probes and exact bag comparisons."""

from __future__ import annotations

import csv
import io
import json
import os
import subprocess
import time
import uuid
from collections import Counter
from decimal import Decimal
from pathlib import Path
from typing import Any

from agent.engines import EngineSession
from agent.oracle import canonical_queries, classify
from agent.sql import select, setup_statements
from agent.sql import statements as parse_statements


class SqlExecutionError(RuntimeError):
    """A failed sequence retains the results completed before the failed statement."""

    def __init__(self, message: str, outputs: list[str]) -> None:
        super().__init__(message)
        self.outputs = outputs


def execute_postgres(sql_sequence: list[str], image: str, timeout_seconds: int = 60) -> dict[str, Any]:
    container = f"recosql-probe-{uuid.uuid4().hex[:12]}"
    started = time.monotonic()
    deadline = started + timeout_seconds
    report: dict[str, Any] = {"statements": [], "image": image, "container_id": container}
    try:
        if not sql_sequence or not 1 <= timeout_seconds <= 120:
            raise ValueError("Provide SQL statements and a timeout between 1 and 120 seconds.")
        sequence = [item for sql in sql_sequence for item in parse_statements(sql)]
        if not sequence:
            raise ValueError("sql_sequence contains no SQL statements.")
        report.update(_start_postgres(container, image, _remaining(deadline)))
        sql_started = time.monotonic()
        try:
            outputs = _psql_sequence(container, sequence, _remaining(deadline))
        except SqlExecutionError as exc:
            report["statements"] = [
                {"sql": sql, "rows": _rows(output), "error": None}
                for sql, output in zip(sequence, exc.outputs, strict=False)
            ]
            if len(exc.outputs) < len(sequence):
                report["statements"].append({"sql": sequence[len(exc.outputs)], "rows": [], "error": str(exc)})
            raise
        report["statements"] = [
            {"sql": sql, "rows": _rows(output), "error": None} for sql, output in zip(sequence, outputs, strict=True)
        ]
        report["sql_time_seconds"] = round(time.monotonic() - sql_started, 3)
        report["error"] = None
    except Exception as exc:
        report["error"] = str(exc)
    finally:
        report.update(_cleanup(container))
        report["elapsed_seconds"] = round(time.monotonic() - started, 3)
    return report


def execute_dbms(sql_sequence: list[str], dbms: str, image: str, timeout_seconds: int = 120) -> dict[str, Any]:
    """Execute a complete sequence in one clean container for a paper-scope DBMS."""
    if dbms.lower() in {"postgres", "postgresql"}:
        return execute_postgres(sql_sequence, image, timeout_seconds)
    started = time.monotonic()
    report: dict[str, Any] = {"dbms": dbms, "image": image, "statements": []}
    session: EngineSession | None = None
    try:
        if not sql_sequence or not 1 <= timeout_seconds <= 300:
            raise ValueError("Provide SQL statements and a timeout between 1 and 300 seconds.")
        sequence = [item for sql in sql_sequence for item in parse_statements(sql)]
        session = EngineSession(dbms, image, timeout_seconds).__enter__()
        report.update(session.metadata)
        for sql in sequence:
            try:
                rows = session.execute(sql)
                report["statements"].append({"sql": sql, "rows": rows, "error": None})
            except Exception as exc:
                report["statements"].append({"sql": sql, "rows": [], "error": str(exc)})
                raise
        report["error"] = None
    except Exception as exc:
        report["error"] = str(exc)
    finally:
        if session is not None:
            session.__exit__(None, None, None)
            report.update(session.cleanup)
        report["elapsed_seconds"] = round(time.monotonic() - started, 3)
    return report


def run_tlp_test(
    test: dict[str, Any], image: str, timeout_seconds: int = 90, dbms: str = "postgresql"
) -> dict[str, Any]:
    report = run_tlp_tests([test], image, timeout_seconds, dbms)
    cases = report.get("cases", [])
    return {**report, **(cases[0] if cases else {})}


def run_tlp_tests(
    tests: list[dict[str, Any]], image: str, timeout_seconds: int = 120, dbms: str = "postgresql"
) -> dict[str, Any]:
    if dbms.lower() in {"postgres", "postgresql"}:
        return _run_postgres_tlp_tests(tests, image, timeout_seconds)
    return _run_engine_tlp_tests(tests, dbms, image, timeout_seconds)


def _run_engine_tlp_tests(tests: list[dict[str, Any]], dbms: str, image: str, timeout_seconds: int) -> dict[str, Any]:
    started = time.monotonic()
    report: dict[str, Any] = {"passed": False, "oracle": "TLP", "dbms": dbms, "cases": [], "image": image}
    session: EngineSession | None = None
    try:
        if not tests or not 1 <= timeout_seconds <= 300:
            raise ValueError("Provide TLP cases and a timeout between 1 and 300 seconds.")
        session = EngineSession(dbms, image, timeout_seconds).__enter__()
        report.update(session.metadata)
        for index, test in enumerate(tests):
            setup = test.get("setup_sql", [])
            if not isinstance(setup, list) or not all(isinstance(sql, str) for sql in setup):
                raise ValueError("setup_sql must be a list of SQL strings.")
            base_query = str(test.get("base_query", ""))
            select(base_query)
            predicate = str(test.get("predicate", "")).strip()
            if not predicate:
                raise ValueError("predicate is required.")
            for sql in setup:
                for statement in setup_statements(sql):
                    session.execute(statement)
            actual = test.get("partition_queries")
            if actual is not None:
                if not isinstance(actual, dict) or set(actual) != {"true", "false", "unknown"}:
                    raise ValueError("partition_queries must provide true, false, and unknown queries.")
                istest = actual
            else:
                istest = {
                    truth: f"SELECT * FROM ({base_query}) AS _recosql_rows WHERE ({predicate}) IS {truth.upper()}"
                    for truth in ("true", "false", "unknown")
                }
            session.begin_snapshot()
            verdict = _cross_form_verdict(session, base_query, predicate, istest)
            if verdict["branch_errors"]:
                session.abort_snapshot()
            else:
                session.finish_snapshot()
            report["cases"].append({"case": index + 1, **verdict, "passed": verdict["outcome"] == "passed"})
        report["passed"] = all(case["passed"] for case in report["cases"])
        report["oracle_mismatch"] = any(case["findings"] for case in report["cases"])
        report["error"] = _tlp_report_error(report)
    except Exception as exc:
        report["error"] = str(exc)
    finally:
        if session is not None:
            session.__exit__(None, None, None)
            report.update(session.cleanup)
        report["elapsed_seconds"] = round(time.monotonic() - started, 3)
    return report


def _cross_form_verdict(
    session: EngineSession, base_query: str, predicate: str, istest: dict[str, str]
) -> dict[str, Any]:
    """Execute the IS-test partitions and SQLancer's canonical partitions over one relation."""
    branch_errors: dict[str, str] = {}
    bags: dict[str, dict[str, Counter[str]]] = {"istest": {}, "canonical": {}}
    original = session.execute(f"SELECT * FROM ({base_query}) AS _recosql_rows", translate_branches=False)
    forms = {"istest": istest, "canonical": canonical_queries(base_query, predicate)}
    for form, branches in forms.items():
        for truth in ("true", "false", "unknown"):
            try:
                bags[form][truth] = _row_bag(session.execute(branches[truth], translate_branches=False))
            except Exception as exc:
                branch_errors[f"{form}_{truth}"] = str(exc)
    return classify(_row_bag(original), bags, branch_errors)


def _tlp_report_error(report: dict[str, Any]) -> str | None:
    if report["passed"]:
        return None
    if report.get("oracle_mismatch"):
        return "The DBMS partitions the relation inconsistently; the case is recorded as a bug candidate."
    return "One or more TLP cases failed."


def _run_postgres_tlp_tests(tests: list[dict[str, Any]], image: str, timeout_seconds: int = 120) -> dict[str, Any]:
    """Test actual partitions for all cases on one database, with a stable snapshot per case."""
    container = f"recosql-test-{uuid.uuid4().hex[:12]}"
    started = time.monotonic()
    deadline = started + timeout_seconds
    report: dict[str, Any] = {"passed": False, "oracle": "TLP", "cases": [], "image": image}
    try:
        if not tests or not 1 <= timeout_seconds <= 120:
            raise ValueError("Provide TLP cases and a timeout between 1 and 120 seconds.")
        sequence: list[str] = []
        offsets: list[int] = []
        for test in tests:
            setup = test.get("setup_sql", [])
            if not isinstance(setup, list) or not all(isinstance(sql, str) for sql in setup):
                raise ValueError("setup_sql must be a list of SQL strings.")
            base_query = str(test.get("base_query", ""))
            select(base_query)
            predicate = str(test.get("predicate", "")).strip()
            if not predicate:
                raise ValueError("predicate is required.")
            relation = f"({base_query}) AS _recosql_rows"
            actual = test.get("partition_queries")
            if actual is not None:
                if not isinstance(actual, dict) or set(actual) != {"true", "false", "unknown"}:
                    raise ValueError("partition_queries must provide true, false, and unknown queries.")
                for query in actual.values():
                    select(query)
                partitions = {
                    truth: f"SELECT row_to_json(_recosql_rows)::text FROM ({query}) AS _recosql_rows"
                    for truth, query in actual.items()
                }
            else:
                partitions = {
                    truth: (
                        f"SELECT row_to_json(_recosql_rows)::text FROM {relation} "
                        f"WHERE ({predicate}) IS {truth.upper()}"
                    )
                    for truth in ("true", "false", "unknown")
                }
            for sql in setup:
                sequence.extend(setup_statements(sql))
            sequence.append("BEGIN ISOLATION LEVEL REPEATABLE READ")
            offsets.append(len(sequence))
            sequence.append(f"SELECT row_to_json(_recosql_rows)::text FROM {relation}")
            sequence.extend(partitions[truth] for truth in ("true", "false", "unknown"))
            sequence.extend(
                f"SELECT row_to_json(_recosql_rows)::text FROM ({query}) AS _recosql_rows"
                for query in canonical_queries(base_query, predicate).values()
            )
            sequence.append("COMMIT")
        report.update(_start_postgres(container, image, _remaining(deadline)))
        outputs = _psql_sequence(container, sequence, _remaining(deadline))
        names = ("original", *(f"istest_{truth}" for truth in ("true", "false", "unknown")))
        names += tuple(f"canonical_{truth}" for truth in ("true", "false", "unknown"))
        for index, offset in enumerate(offsets):
            bags = {name: _json_bag(outputs[offset + branch]) for branch, name in enumerate(names)}
            original = bags.pop("original")
            forms = {
                form: {truth: bags[f"{form}_{truth}"] for truth in ("true", "false", "unknown")}
                for form in ("istest", "canonical")
            }
            verdict = classify(original, forms, {})
            report["cases"].append({"case": index + 1, **verdict, "passed": verdict["outcome"] == "passed"})
        report["passed"] = all(case["passed"] for case in report["cases"])
        report["oracle_mismatch"] = any(case["findings"] for case in report["cases"])
        report["error"] = _tlp_report_error(report)
    except Exception as exc:
        report["error"] = str(exc)
    finally:
        report.update(_cleanup(container))
        report["elapsed_seconds"] = round(time.monotonic() - started, 3)
    return report


def _remaining(deadline: float) -> float:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("The PostgreSQL operation exceeded its whole-operation timeout.")
    return remaining


def _start_postgres(container: str, image: str, timeout: float) -> dict[str, Any]:
    started = time.monotonic()
    deadline = started + timeout
    _docker(
        [
            "run",
            "--detach",
            "--rm",
            "--name",
            container,
            "--env",
            "POSTGRES_PASSWORD=recosql-local",
            "--env",
            "POSTGRES_DB=recosql",
            *(
                ["--label", f"recosql.run_id={Path(os.environ['RECOSQL_RUN_DIR']).name}"]
                if os.getenv("RECOSQL_RUN_DIR")
                else []
            ),
            image,
        ],
        timeout,
    )
    _wait_postgres(container, _remaining(deadline))
    return {
        "readiness_time_seconds": round(time.monotonic() - started, 3),
        "engine_version": _docker(
            ["exec", container, "psql", "-X", "-At", "-U", "postgres", "-d", "recosql", "-c", "SHOW server_version"],
            _remaining(deadline),
        ).stdout.strip(),
        "image_digest": _docker(
            ["image", "inspect", "--format", "{{.Id}}", image], _remaining(deadline)
        ).stdout.strip(),
    }


def _cleanup(container: str) -> dict[str, Any]:
    try:
        result = subprocess.run(
            ["docker", "rm", "--force", container], capture_output=True, text=True, timeout=15, check=False
        )
        # --rm can have removed the container before explicit cleanup.
        if result.returncode and "No such container" not in result.stderr:
            return {"cleanup_status": "failed", "cleanup_error": result.stderr.strip()}
        return {"cleanup_status": "removed"}
    except (OSError, subprocess.TimeoutExpired) as exc:
        return {"cleanup_status": "failed", "cleanup_error": str(exc)}


def cleanup_run_containers(run_id: str) -> dict[str, Any]:
    """Remove only this run's labelled probes if an interrupted MCP process could not clean up."""
    try:
        result = _docker(["ps", "-aq", "--filter", f"label=recosql.run_id={run_id}"], 15)
        containers = result.stdout.split()
        if containers:
            _docker(["rm", "--force", *containers], 15)
        return {"status": "removed", "containers": containers}
    except Exception as exc:
        return {"status": "failed", "error": str(exc)}


def _docker(args: list[str], timeout: float) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout, check=False)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or f"docker {args[0]} failed")
    return result


def _wait_postgres(container: str, timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        result = subprocess.run(
            ["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres", "-d", "recosql"],
            capture_output=True,
            text=True,
            timeout=min(5, remaining),
            check=False,
        )
        if result.returncode == 0:
            return
        time.sleep(min(0.2, max(0, deadline - time.monotonic())))
    raise TimeoutError(f"PostgreSQL did not become ready in {timeout}s.")


def _psql_sequence(container: str, sql_sequence: list[str], timeout: float) -> list[str]:
    """Use one connection, random framing markers, and CSV to retain tabs/newlines in cells."""
    prefix = f"__RECOSQL_{uuid.uuid4().hex}_"
    markers = [f"{prefix}{index}__" for index in range(len(sql_sequence))]
    script: list[str] = [f"SET statement_timeout = {max(1, int(timeout * 1000))};"]
    for marker, sql in zip(markers, sql_sequence, strict=True):
        if len(parse_statements(sql)) != 1:
            raise ValueError("Each sequence entry must contain exactly one SQL statement.")
        script.extend([f"\\echo {marker}", sql.strip().removesuffix(";") + ";"])
    try:
        result = subprocess.run(
            [
                "docker",
                "exec",
                "-i",
                container,
                "psql",
                "-X",
                "-q",
                "-t",
                "--csv",
                "-P",
                "null=\\N",
                "-v",
                "ON_ERROR_STOP=1",
                "-U",
                "postgres",
                "-d",
                "recosql",
            ],
            input="\n".join(script) + "\n",
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        partial = exc.stdout or ""
        if isinstance(partial, bytes):
            partial = partial.decode(errors="replace")
        # A following marker certifies that the previous result completed.
        outputs = _sequence_outputs(partial, markers)
        raise SqlExecutionError(f"PostgreSQL sequence exceeded its {timeout:g}s timeout.", outputs[:-1]) from exc
    text_outputs = _sequence_outputs(result.stdout, markers)
    if result.returncode:
        # The last marker precedes the failed statement, so its result is incomplete.
        raise SqlExecutionError(result.stderr.strip() or "psql sequence failed", text_outputs[:-1])
    if len(text_outputs) != len(sql_sequence):
        raise RuntimeError(f"psql returned {len(text_outputs)} results for {len(sql_sequence)} statements.")
    return text_outputs


def _sequence_outputs(stdout: str, markers: list[str]) -> list[str]:
    outputs: list[list[str]] = []
    current: list[str] | None = None
    marker_set = set(markers)
    for line in stdout.splitlines():
        if line in marker_set:
            current = []
            outputs.append(current)
        elif current is not None:
            current.append(line)
    return ["\n".join(lines) + ("\n" if lines else "") for lines in outputs]


def _rows(stdout: str) -> list[list[str]]:
    return list(csv.reader(io.StringIO(stdout)))


class _JsonObject(tuple):
    """Keep duplicate field names in row_to_json, which to_jsonb would discard."""


def _canonical(value: Any) -> Any:
    if isinstance(value, Decimal):
        sign, digits, exponent = value.as_tuple()
        if not isinstance(exponent, int):
            return ("number", str(value))
        digits = list(digits)
        while len(digits) > 1 and digits[-1] == 0:
            digits.pop()
            exponent += 1
        if not any(digits):
            return ("number", 0, (0,), 0)
        return ("number", sign, digits, exponent)
    if isinstance(value, _JsonObject):
        return ("object", sorted(((key, _canonical(item)) for key, item in value), key=lambda pair: pair[0]))
    if isinstance(value, list):
        return ("array", [_canonical(item) for item in value])
    return (type(value).__name__, value)


def _json_bag(stdout: str) -> Counter[str]:
    rows: Counter[str] = Counter()
    for cells in _rows(stdout):
        if cells:
            value = json.loads(cells[0], parse_float=Decimal, parse_int=Decimal, object_pairs_hook=_JsonObject)
            rows[json.dumps(_canonical(value), ensure_ascii=False, separators=(",", ":"))] += 1
    return rows


def _row_bag(rows: list[list[Any]]) -> Counter[str]:
    """Canonical bag for values returned through heterogeneous DBMS clients."""
    bag: Counter[str] = Counter()
    for row in rows:
        canonical = [_canonical(value) for value in row]
        bag[json.dumps(canonical, ensure_ascii=False, separators=(",", ":"), default=str)] += 1
    return bag
