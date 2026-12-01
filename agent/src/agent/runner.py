"""Run RecoSQL in an isolated SQLancer++ copy through the pinned Codex CLI."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import uuid
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from agent.config import (
    CODEX_MODEL,
    CODEX_PACKAGE,
    CODEX_REASONING_EFFORT,
    DBMS_SPECS,
    MAX_ACTIONS,
    db_image,
    normalize_dbms,
)
from agent.docker import cleanup_run_containers, run_tlp_test
from agent.sessions import run_captured, run_codex
from agent.store import RunStore
from agent.validation import validate_generated_sql

GENERATOR_SOURCE = Path("src/sqlancer/general/recosql/RecoSqlGenerator.java")
SMOKE_SETUP = [
    "DROP TABLE IF EXISTS recosql_events",
    "CREATE TABLE recosql_events (id INTEGER, amount INTEGER)",
    "INSERT INTO recosql_events VALUES (1, 25), (2, 45), (0, 30), (NULL, 10)",
]
SMOKE_BASE_QUERY = (
    "SELECT id, SUM(CAST(amount AS DECIMAL(20, 0))) OVER "
    "(ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running_total FROM recosql_events"
)
SMOKE_PREDICATE = "id > 0"
IGNORED_COPY_ITEMS = {
    ".git",
    ".idea",
    ".pydeps",
    ".pytest_cache",
    ".venv",
    "__pycache__",
    "build",
    "codex-tasks",
    "dist",
    "logs",
    "output",
    "target",
}
SECRET_ENV_VARS = ("SERPER_API_KEY", "CRAWL4AI_TOKEN")
CODEX_ENV_ALLOWLIST = {
    "ALL_PROXY",
    "CODEX_HOME",
    "HOME",
    "JAVA_HOME",
    "HTTP_PROXY",
    "HTTPS_PROXY",
    "LANG",
    "LC_ALL",
    "LOGNAME",
    "NO_PROXY",
    "NPM_CONFIG_CACHE",
    "NPM_CONFIG_REGISTRY",
    "NODE_EXTRA_CA_CERTS",
    "NODE_OPTIONS",
    "PATH",
    "SHELL",
    "SSL_CERT_FILE",
    "TERM",
    "TMPDIR",
    "USER",
    "XDG_CACHE_HOME",
    "XDG_CONFIG_HOME",
    "all_proxy",
    "http_proxy",
    "https_proxy",
    "no_proxy",
    "npm_config_cache",
    "npm_config_registry",
}


def run_matrix(project_dir: Path, task: str | None = None, demo: bool = False) -> Path:
    """Run every paper-scope DBMS with the inherited WHERE-TLP oracle."""
    project_dir = project_dir.resolve()
    matrix_id = "matrix-" + datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    matrix_dir = project_dir / "output" / matrix_id
    matrix_dir.mkdir(parents=True, exist_ok=False)
    store = RunStore(matrix_dir)
    rows: list[dict[str, Any]] = []
    for dbms in DBMS_SPECS:
        prior_runs = {
            path.name
            for path in (project_dir / "output").iterdir()
            if path.is_dir() and not path.name.startswith("matrix-")
        }
        try:
            output = run_agent(project_dir, demo=demo, task=task, dbms=dbms)
            summary = RunStore(output).load_json("run.json", {})
            rows.append(
                {
                    "dbms": dbms,
                    "oracle": "WHERE-TLP",
                    "image": DBMS_SPECS[dbms].image,
                    "run_dir": str(output),
                    "status": summary.get("status", "failed"),
                    "checks": summary.get("checks", {}),
                }
            )
        except Exception as exc:
            candidates = [
                path
                for path in (project_dir / "output").iterdir()
                if path.is_dir() and not path.name.startswith("matrix-") and path.name not in prior_runs
            ]
            rows.append(
                {
                    "dbms": dbms,
                    "oracle": "WHERE-TLP",
                    "image": DBMS_SPECS[dbms].image,
                    "run_dir": str(candidates[0]) if len(candidates) == 1 else None,
                    "status": "failed",
                    "error": str(exc),
                }
            )
    passed = all(row["status"] == "passed" for row in rows)
    store.save_json(
        "matrix.json",
        {
            "matrix_id": matrix_id,
            "model": CODEX_MODEL,
            "codex_cli": CODEX_PACKAGE,
            "reasoning_effort": CODEX_REASONING_EFFORT,
            "oracle": "WHERE-TLP",
            "runs": rows,
            "status": "passed" if passed else "failed",
            "completed_at": datetime.now(UTC).isoformat(),
        },
    )
    if not passed:
        raise RuntimeError(f"One or more matrix runs failed; see {matrix_dir}")
    return matrix_dir


def run_agent(
    project_dir: Path, demo: bool, image: str | None = None, task: str | None = None, dbms: str | None = None
) -> Path:
    project_dir = project_dir.resolve()
    selected_dbms = normalize_dbms(dbms)
    run_id = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    output_dir = project_dir / "output" / run_id
    output_dir.mkdir(parents=True, exist_ok=False)
    store = RunStore(output_dir)
    workspace = output_dir / "sqlancer-plus-plus"
    initial_manifest: dict[str, str] = {}
    source_manifest: dict[str, str] = {}
    sqlancer_source = project_dir.parent / "sqlancer-plus-plus"
    store.save_json(
        "run.json",
        {
            "run_id": run_id,
            "status": "starting",
            "model": CODEX_MODEL,
            "codex_cli": CODEX_PACKAGE,
            "reasoning_effort": CODEX_REASONING_EFFORT,
            "dbms": selected_dbms,
            "oracle": "WHERE-TLP",
            "action_budget": MAX_ACTIONS,
            "created_at": datetime.now(UTC).isoformat(),
        },
    )
    try:
        try:
            preflight = _check_runtime()
        except Exception as exc:
            store.save_json("preflight.json", {"ready": False, "error": str(exc)})
            raise
        store.save_json("preflight.json", preflight)
        if not sqlancer_source.is_dir():
            raise FileNotFoundError(f"SQLancer++ checkout not found: {sqlancer_source}")
        source_metadata = _source_metadata(sqlancer_source)
        source_manifest = _file_manifest(sqlancer_source)
        shutil.copytree(sqlancer_source, workspace, ignore=_copy_ignore)
        subprocess.run(["git", "init", "--quiet", "--template="], cwd=workspace, check=True, capture_output=True)
        initial_manifest = _file_manifest(workspace)
        store.save_json(
            "sqlancer-source.json",
            {**source_metadata, "copied_file_count": len(initial_manifest), "files": initial_manifest},
        )
        return _complete_run(project_dir, demo, selected_dbms, image, task, output_dir, workspace)
    except BaseException as exc:
        summary = store.load_json("run.json", {})
        store.save_json(
            "run.json",
            {
                **summary,
                "status": "failed",
                "error": str(exc),
                "output_dir": str(output_dir),
                "completed_at": datetime.now(UTC).isoformat(),
                "actions": store.action_count,
            },
        )
        if isinstance(exc, KeyboardInterrupt):
            raise
        raise RuntimeError(f"{exc}; see {output_dir}") from exc
    finally:
        _extract_react_messages(output_dir / "react-events.jsonl", output_dir / "react-messages.jsonl")
        _copy_output_message(output_dir)
        if initial_manifest:
            store.save_json("sqlancer-changes.json", _manifest_diff(initial_manifest, _file_manifest(workspace)))
        if (output_dir / "react-sessions.json").exists():
            store.save_json("docker-cleanup.json", cleanup_run_containers(run_id))
        if source_manifest:
            changes = _manifest_diff(source_manifest, _file_manifest(sqlancer_source))
            unchanged = not any(changes.values())
            store.save_json("sqlancer-source-integrity.json", {"unchanged": unchanged, **changes})
            summary = store.load_json("run.json", {})
            summary.setdefault("checks", {})["source_checkout_unchanged"] = unchanged
            if not unchanged:
                summary.update(status="failed", error="Source SQLancer++ checkout changed during the run.")
            store.save_json("run.json", summary)
            if not unchanged:
                raise RuntimeError(f"Source SQLancer++ checkout changed during the run; see {output_dir}.")


def _complete_run(
    project_dir: Path,
    demo: bool,
    selected_dbms: str,
    image: str | None,
    task: str | None,
    output_dir: Path,
    workspace: Path,
) -> Path:
    run_id = output_dir.name
    selected_image = image or db_image(selected_dbms)
    (output_dir / "task.md").write_text(_task_prompt(demo, selected_dbms, selected_image, task), encoding="utf-8")
    schema_path = output_dir / "final-schema.json"
    schema_path.write_text(json.dumps(_final_schema(), indent=2), encoding="utf-8")

    version = _codex_version()
    if version != "0.161.0":
        raise RuntimeError(f"Expected pinned Codex CLI 0.161.0, received {version!r}")

    command = _codex_command(project_dir, output_dir, workspace, schema_path)
    environment = _codex_environment()
    environment.update(
        {
            "RECOSQL_DEMO": "1" if demo else "0",
            "RECOSQL_RUN_DIR": str(output_dir),
            "RECOSQL_DBMS": selected_dbms,
            "RECOSQL_DB_IMAGE": selected_image,
            "RECOSQL_SQLANCER_DIR": str(workspace),
        }
    )
    result = run_codex(
        command, environment, workspace, (output_dir / "task.md").read_text(encoding="utf-8"), output_dir
    )

    store = RunStore(output_dir)
    actions = store.action_count
    bank = store.load_json("bank.json", [])
    tool_calls = _tool_names(output_dir / "tool-events.jsonl")
    successful_tools = _tool_names(output_dir / "tool-events.jsonl", successful_only=True)
    sessions = store.load_json("react-sessions.json", [])
    fold_count = sum(session.get("status") == "folded" for session in sessions)
    summary: dict[str, Any] = {
        "run_id": run_id,
        "codex_cli": CODEX_PACKAGE,
        "model": CODEX_MODEL,
        "reasoning_effort": CODEX_REASONING_EFFORT,
        "dbms": selected_dbms,
        "oracle": "cross-form WHERE-TLP",
        "actions": actions,
        "action_budget": MAX_ACTIONS,
        "tool_calls": sorted(tool_calls),
        "successful_tool_calls": sorted(successful_tools),
        "session_count": len(sessions),
        "fold_count": fold_count,
        "template_count": len(bank),
        "sqlancer_workspace": str(workspace),
        "cli_exit_code": result.returncode,
        "created_at": store.load_json("run.json", {}).get("created_at"),
    }
    checks: dict[str, bool] = {
        "cli_completed": result.returncode == 0,
        "action_budget_respected": actions <= MAX_ACTIONS,
        "template_admitted": bool(bank),
        "sqlancer_copy_created": workspace.is_dir(),
    }
    if demo:
        required_tools = {"search", "read", "execute", "fold", "combine"}
        checks["all_five_tools_used"] = required_tools.issubset(successful_tools)
        checks["fold_replaced_context"] = fold_count > 0 and len(sessions) > fold_count

    if bank:
        report = run_tlp_test(bank[0].get("testing", {}), selected_image, timeout_seconds=300, dbms=selected_dbms)
        store.save_json("testing.json", report)
        summary["testing"] = report
        findings = list(report.get("findings") or [])
        if findings:
            store.update_json(
                "candidates.json",
                lambda items: [
                    *items,
                    {
                        "stage": "template-admission",
                        "template_id": bank[0].get("template_id"),
                        "findings": findings,
                        "row_counts": report.get("row_counts", {}),
                        "branch_errors": report.get("branch_errors", {}),
                    },
                ],
                [],
            )
        # An inconsistent partitioning implicates the DBMS, so it is a discovery rather than a
        # failed check; only a case the oracle could not evaluate at all fails the run.
        summary["bug_candidate"] = bool(findings)
        checks["tlp_test_passed"] = report.get("passed") is True or bool(findings)

    generator = (
        _build_and_run_generator(workspace, output_dir, selected_dbms, selected_image, bank)
        if result.returncode == 0 and bank
        else {
            "built": False,
            "generated_sql": False,
            "error": "Codex CLI did not complete successfully or no template was admitted.",
        }
    )
    summary["generator"] = generator
    checks["generator_built"] = generator.get("built") is True
    checks["generated_sql_written"] = generator.get("generated_sql") is True
    checks["generator_tlp_partitions_valid"] = generator.get("partition_form_valid") is True
    checks["generated_sql_executed"] = generator.get("execution_passed") is True
    mismatch_cases = int(generator.get("oracle_mismatch_cases") or 0)
    checks["generated_sql_tlp_passed"] = generator.get("generated_tlp_passed") is True or mismatch_cases > 0
    summary["oracle_findings"] = generator.get("oracle_findings", [])
    summary["bug_candidate"] = summary.get("bug_candidate") or mismatch_cases > 0
    if demo:
        checks["generated_sql_covers_true_false_unknown"] = generator.get("all_outcomes_observed") is True

    store.save_json(
        "run.json",
        {
            **summary,
            "checks": checks,
            "status": "passed" if all(checks.values()) else "failed",
            "completed_at": datetime.now(UTC).isoformat(),
        },
    )

    if not all(checks.values()):
        stderr_tail = _tail(output_dir / "codex-stderr.log")
        raise RuntimeError(
            f"RecoSQL run did not pass: {json.dumps(checks, ensure_ascii=False)}. "
            f"See {output_dir}; last Codex stderr lines: {stderr_tail}"
        )
    return output_dir


def _copy_ignore(_directory: str, names: list[str]) -> set[str]:
    ignored: set[str] = set()
    for name in names:
        if name in IGNORED_COPY_ITEMS or name.startswith(".env") or (Path(_directory) / name).is_symlink():
            ignored.add(name)
        elif name.endswith((".class", ".log", ".pyc", ".tmp")):
            ignored.add(name)
    return ignored


def _source_metadata(source: Path) -> dict[str, Any]:
    def git_value(*args: str) -> str | None:
        result = subprocess.run(["git", "-C", str(source), *args], capture_output=True, text=True, check=False)
        # Porcelain status uses a leading space as one of its two status columns.
        return result.stdout.rstrip("\r\n") if result.returncode == 0 else None

    status = git_value("status", "--short") or ""
    return {
        "source_path": str(source),
        "git_head": git_value("rev-parse", "HEAD"),
        "git_branch": git_value("branch", "--show-current"),
        "source_worktree_changes": [line[3:] for line in status.splitlines() if len(line) > 3],
        "copied_at": datetime.now(UTC).isoformat(),
    }


def _file_manifest(root: Path) -> dict[str, str]:
    manifest: dict[str, str] = {}
    for path in sorted(root.rglob("*")):
        if not path.is_file() or path.is_symlink():
            continue
        if any(part in IGNORED_COPY_ITEMS for part in path.relative_to(root).parts):
            continue
        if path.name.startswith(".env") or path.suffix in {".class", ".log", ".pyc", ".tmp"}:
            continue
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        manifest[path.relative_to(root).as_posix()] = digest
    return manifest


def _manifest_diff(before: dict[str, str], after: dict[str, str]) -> dict[str, list[str]]:
    old_paths, new_paths = set(before), set(after)
    return {
        "added": sorted(new_paths - old_paths),
        "modified": sorted(path for path in old_paths & new_paths if before[path] != after[path]),
        "deleted": sorted(old_paths - new_paths),
    }


def _codex_version() -> str:
    command = ["npx", "--yes", CODEX_PACKAGE, "--version"]
    result = run_captured(command, cwd=Path.cwd(), timeout=180, environment=_codex_environment())
    if result.returncode:
        raise RuntimeError(f"Could not start {CODEX_PACKAGE}: {result.stderr.strip()}")
    match = re.search(r"(?:codex-cli\s+)?(\d+\.\d+\.\d+)", result.stdout)
    if not match:
        raise RuntimeError(f"Could not parse pinned Codex version: {result.stdout.strip()}")
    return match.group(1)


def _check_runtime() -> dict[str, Any]:
    binaries = {name: shutil.which(name) for name in ("uv", "npx", "git", "java", "mvn", "docker")}
    missing = [name for name, path in binaries.items() if path is None]
    if missing:
        raise RuntimeError(f"Missing runtime executables: {', '.join(missing)}. Restore these before starting Codex.")
    daemon = run_captured(["docker", "info", "--format", "{{.ServerVersion}}"], Path.cwd(), 15, _codex_environment())
    if daemon.returncode:
        raise RuntimeError(f"Docker daemon is unavailable: {daemon.stderr.strip()}")
    return {"ready": True, "executables": binaries, "docker_server_version": daemon.stdout.strip()}


def _codex_command(project_dir: Path, run_dir: Path, workspace: Path, schema_path: Path) -> list[str]:
    mcp_args = ["run", "--project", str(project_dir), "recosql-mcp"]
    env_vars = ["RECOSQL_DEMO", "RECOSQL_RUN_DIR", "RECOSQL_DBMS", "RECOSQL_DB_IMAGE", "RECOSQL_SQLANCER_DIR"]
    config = [
        f'mcp_servers.recosql.command="{shutil.which("uv") or "uv"}"',
        f"mcp_servers.recosql.args={json.dumps(mcp_args)}",
        f"mcp_servers.recosql.cwd={json.dumps(str(project_dir))}",
        f"mcp_servers.recosql.env_vars={json.dumps(env_vars)}",
        "mcp_servers.recosql.startup_timeout_sec=60",
        "mcp_servers.recosql.tool_timeout_sec=180",
        'mcp_servers.recosql.default_tools_approval_mode="approve"',
        "mcp_servers.recosql.enabled=true",
        f'model_reasoning_effort="{CODEX_REASONING_EFFORT}"',
    ]
    command = [
        "npx",
        "--yes",
        CODEX_PACKAGE,
        "exec",
        "--json",
        "--model",
        CODEX_MODEL,
        "--sandbox",
        "workspace-write",
        "--skip-git-repo-check",
        "--cd",
        str(workspace),
        "--output-schema",
        str(schema_path),
        "--output-last-message",
        str(run_dir / "codex-final.json"),
    ]
    for value in config:
        command.extend(["--config", value])
    command.append("-")
    return command


def _codex_environment() -> dict[str, str]:
    """Pass only runtime essentials into Codex; tool secrets are loaded by the MCP child."""
    environment = {
        name: value for name, value in os.environ.items() if name in CODEX_ENV_ALLOWLIST and name not in SECRET_ENV_VARS
    }
    for name in tuple(environment):
        if name.lower().endswith("proxy"):
            authority = environment[name].split("://", maxsplit=1)[-1].split("/", maxsplit=1)[0]
            if "@" in authority:
                environment.pop(name)
    return environment


def _task_prompt(demo: bool, dbms: str, image: str, task: str | None) -> str:
    delivery = """The current working directory is a fresh, isolated copy of the root SQLancer++ checkout.
Do not edit the root checkout. Use MCP for web evidence, DBMS probes, folding, and template admission.
Use shell only to inspect, build, and run code inside this copied SQLancer++ workspace.

In addition to the admitted RecoSQL template, deliver a runnable SQL generator in this workspace:
- Add src/sqlancer/general/recosql/RecoSqlGenerator.java in package sqlancer.general.recosql.
- Make its main accept --count N, --seed N, and --output FILE; defaults are 10, 42, and stdout.
- Generate concrete SQL instances from the admitted feature interaction and its random suppliers.
- Keep generated cases deterministic for a fixed seed and valid for the requested DBMS.
- Give every created relation a safe name derived from both the generator seed and case index.
  Batch seeds change, so names must not collide across batches.
- Each partition must be an outer SELECT of relation columns (or *) from a subquery;
  compute window functions, aggregates, DISTINCT, and limits inside that subquery.
- For TLP, emit `WHERE (predicate) IS TRUE`, `IS FALSE`, and `IS UNKNOWN`; `NOT predicate` is not the FALSE partition.
- Emit exactly those three partition SELECTs per case, with setup statements before them.
  Do not emit a standalone unpartitioned SELECT.
- Include data witnesses for TRUE, FALSE, and UNKNOWN when constructing each test relation.
- In every `combine` call, make the sketch itself one TLP branch with
  `WHERE ({{predicate}}) IS TRUE`; do not omit `IS TRUE`.
- Set `testing.base_query` to that resolved SELECT before its outer WHERE.
- Set `testing.predicate` to that exact WHERE expression, `testing.setup_sql` to a list, and `source_refs` to exact URLs
  returned by successful `read` calls.
- Build with `mvn -q -Dmaven.test.skip=true -DskipTests package` and run the class from target/sqlancer-2.0.0.jar.
- Write a non-empty SQL file and document the exact build/run command in
  `recosql-generator-README.md`. Do not claim compilation or SQL execution unless observed.

Your final JSON must include generator_path and generated_sql_path relative to this workspace/run.
"""
    if demo:
        details = f"""Smoke task: construct one portable {dbms} interaction combining an integer supplier,
DECIMAL casting, and a window aggregate. Call all five MCP tools in this order:
search, read the returned URL, execute the SQL probe, fold the exploration, then combine the template.
Use DBMS `{dbms}`, the fixed Docker image `{image}`, and complete within the 32-action budget.

For execute, run these SQL statements in order:
{json.dumps(SMOKE_SETUP, ensure_ascii=False)}
{SMOKE_BASE_QUERY}

For combine, provide contract objects with id, input_type, and output_type named
integer_supplier, decimal_cast, and window_sum, with compatible types
and dependency edges integer_supplier -> decimal_cast -> window_sum. Use exactly two holes named
amount_expr and predicate; each binding must include expression, type, and supplier.
The sketch's outer WHERE must be `WHERE ({{predicate}}) IS TRUE`.
Set testing.base_query to the resolved SELECT without that outer WHERE:
{SMOKE_BASE_QUERY}
Set testing.predicate to `{SMOKE_PREDICATE}` and testing.setup_sql to the SQL setup above.
Use a TLP oracle with boundary `outer relation`, deterministic=true, stable_snapshot=true,
and bag_semantics=true. Include at least one row with id > 0, id = 0, and id = NULL.
Keep the URL returned by read in source_refs.

For each generated case, emit exactly three outer-relation selections using
`WHERE (predicate) IS TRUE`, `WHERE (predicate) IS FALSE`, and
`WHERE (predicate) IS UNKNOWN`. Do not substitute `NOT predicate` for the FALSE branch.
After combine admits the template, write the Java generator, build it, and generate ten SQL cases.
The final response should name the admitted template and the two delivered relative paths."""
    else:
        assignment = f"""Authoritative campaign assignment:
DBMS: {dbms}
Pinned Docker image: {image}
Oracle: deterministic WHERE-TLP at the outer relation boundary, with stable snapshot and bag semantics.
These values are fixed by the campaign controller. Use them for every search, probe, and admission.
Do not ask the user to choose or supply them."""
        details = (
            f"{assignment}\n\n{task}"
            if task
            else f"""{assignment}

Explore the feature interaction described by this task. Use the admitted feature bank
as the input to a reusable SQL generator extension."""
        )
    return f"""You are RecoSQL, an autonomous SQL generator construction agent. Use the five MCP tools:
search, read, execute, fold, and combine. Keep provenance and execution status in the run output.

{delivery}

{details}"""


def _final_schema() -> dict[str, Any]:
    return {
        "type": "object",
        "properties": {
            "status": {"type": "string"},
            "summary": {"type": "string"},
            "template_ids": {"type": "array", "items": {"type": "string"}},
            "generator_path": {"type": "string"},
            "generated_sql_path": {"type": "string"},
        },
        "required": ["status", "summary", "template_ids", "generator_path", "generated_sql_path"],
        "additionalProperties": False,
    }


def _build_and_run_generator(
    workspace: Path,
    output_dir: Path,
    dbms: str,
    image: str,
    templates: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    source = workspace / GENERATOR_SOURCE
    if not source.is_file():
        return {"built": False, "generated_sql": False, "error": f"Missing {GENERATOR_SOURCE}."}

    _archive_generator(workspace, output_dir, dbms)
    try:
        build = run_captured(
            ["mvn", "-q", "-Dmaven.test.skip=true", "-DskipTests", "package"],
            cwd=workspace,
            timeout=900,
            environment=_codex_environment(),
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        (output_dir / "sqlancer-build.log").write_text(_exception_log(exc), encoding="utf-8")
        return {"built": False, "generated_sql": False, "error": str(exc)}

    (output_dir / "sqlancer-build.log").write_text(build.stdout + build.stderr, encoding="utf-8")
    if build.returncode:
        return {
            "built": False,
            "generated_sql": False,
            "build_exit_code": build.returncode,
            "error": _tail(output_dir / "sqlancer-build.log"),
        }

    sql_path = output_dir / "generated-sql.sql"
    command = [
        "java",
        "-cp",
        "target/sqlancer-2.0.0.jar",
        "sqlancer.general.recosql.RecoSqlGenerator",
        "--count",
        "10",
        "--seed",
        "42",
        "--output",
        str(sql_path),
    ]
    try:
        generated = run_captured(
            command,
            cwd=workspace,
            timeout=120,
            environment=_codex_environment(),
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        (output_dir / "generator-run.log").write_text(_exception_log(exc), encoding="utf-8")
        return {"built": True, "generated_sql": False, "error": str(exc)}

    (output_dir / "generator-run.log").write_text(generated.stdout + generated.stderr, encoding="utf-8")
    has_sql = sql_path.is_file() and sql_path.stat().st_size > 0
    validation = validate_generated_sql(sql_path, dbms, image, output_dir, templates) if has_sql else {}
    return {
        "built": True,
        "build_exit_code": build.returncode,
        "generated_sql": generated.returncode == 0 and has_sql,
        "generator_exit_code": generated.returncode,
        "generated_sql_path": str(sql_path),
        "generated_sql_bytes": sql_path.stat().st_size if has_sql else 0,
        "generator_command": command,
        "error": None if generated.returncode == 0 and has_sql else _tail(output_dir / "generator-run.log"),
        **validation,
    }


def _exception_log(exc: Exception) -> str:
    chunks = [str(exc)]
    for name in ("output", "stderr"):
        value = getattr(exc, name, None)
        if value:
            chunks.append(value.decode(errors="replace") if isinstance(value, bytes) else str(value))
    return "\n".join(chunks)


def _archive_generator(workspace: Path, output_dir: Path, dbms: str) -> None:
    generator_dir = output_dir / "sql-generator"
    source = workspace / GENERATOR_SOURCE
    archived_source = generator_dir / GENERATOR_SOURCE
    archived_source.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, archived_source)
    run_script = generator_dir / "run.sh"
    run_script.write_text(
        """#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PROJECT_DIR="${RUN_DIR}/sqlancer-plus-plus"
cd "${PROJECT_DIR}"
mvn -q -Dmaven.test.skip=true -DskipTests package
java -cp target/sqlancer-2.0.0.jar sqlancer.general.recosql.RecoSqlGenerator \\
  --count "${{RECOSQL_SQL_COUNT:-10}}" --seed "${{RECOSQL_SQL_SEED:-42}}" \\
  --output "${{RUN_DIR}}/generated-sql.sql"
""",
        encoding="utf-8",
    )
    run_script.chmod(0o755)
    (generator_dir / "README.md").write_text(
        f"""# Generated SQL generator

The runnable implementation is `src/sqlancer/general/recosql/RecoSqlGenerator.java`.
The complete isolated SQLancer++ workspace is in `../sqlancer-plus-plus/`.
Generated SQL from this run is in `../generated-sql.sql`.

The selected DBMS is `{dbms}`. Each TLP case uses disjoint `IS TRUE`, `IS FALSE`,
and `IS UNKNOWN` outer partitions. The controller compiles the class, executes
the emitted batch against the selected DBMS image, and checks every case against
its emitted partitions. DBMS-specific snapshot boundaries belong to the controller,
so generated SQL should contain only setup statements and the three partition queries.

Rebuild and regenerate the SQL with:

```bash
./run.sh
```

Set `RECOSQL_SQL_COUNT` or `RECOSQL_SQL_SEED` to change the deterministic generation
count or seed. The output SQL file is replaced on each run.
""",
        encoding="utf-8",
    )


def _extract_react_messages(events_path: Path, messages_path: Path) -> None:
    """Keep every completed CLI event that carries a user/model/tool message or result."""
    if not events_path.exists():
        return
    with events_path.open(encoding="utf-8") as source, messages_path.open("w", encoding="utf-8") as target:
        for line in source:
            try:
                event = json.loads(line)
            except json.JSONDecodeError:
                continue
            if event.get("type") in {"item.completed", "recosql.user_message"}:
                target.write(json.dumps(event, ensure_ascii=False) + "\n")


def _copy_output_message(output_dir: Path) -> None:
    source = output_dir / "codex-final.json"
    if not source.exists():
        return
    text = source.read_text(encoding="utf-8")
    try:
        value = json.loads(text)
    except json.JSONDecodeError:
        value = {"text": text}
    (output_dir / "final-message.json").write_text(
        json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def _tool_names(path: Path, successful_only: bool = False) -> set[str]:
    if not path.exists():
        return set()
    names: set[str] = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        result = event.get("result", {})
        if successful_only and (
            event.get("action") is None
            or result.get("error")
            or result.get("accepted") is False
            or result.get("eligibility") is False
        ):
            continue
        names.add(event.get("tool", ""))
    return names - {""}


def _tail(path: Path, lines: int = 20) -> str:
    if not path.exists():
        return "(no log)"
    return "\n".join(path.read_text(encoding="utf-8", errors="replace").splitlines()[-lines:])
