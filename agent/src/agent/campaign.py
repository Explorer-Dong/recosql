"""Run a bounded, long-duration TLP campaign using an admitted RecoSQL generator."""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import time
import uuid
from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from agent.config import DBMS_SPECS
from agent.docker import _row_bag, cleanup_run_containers
from agent.engines import EngineSession
from agent.oracle import (
    FORMS,
    TRUTHS,
    canonical_queries,
    classify,
    expand_predicate,
    istest_query,
    predicate_forms,
    probe_forms,
)
from agent.sql import GeneratedCase, generated_cases, setup_relation_names, setup_relation_parts, setup_statements
from agent.store import RunStore

GENERATOR_SOURCE = Path("src/sqlancer/general/recosql/RecoSqlGenerator.java")
QUALIFIED_IMAGE_DIGESTS = {
    "cratedb": "sha256:6d05c1bbfe413f438b276703a37954ccb2a24abed1edbfbb7ce0defbef6d3a4d",
    "cockroachdb": "sha256:c0d1b548bbc48149e3a62b29a6fbde7a8fd38092ddfbee009580adb33a84336e",
    "duckdb": "sha256:6f42e04517e2445b525d105dcfd12ef774c30d29f7e124c72daaf655fcffc0bb",
    "monetdb": "sha256:a71e6e8c8402beadc51aebf944b465ee5b185c7ae4a9e6808b5d9133ee921786",
    "tidb": "sha256:df168c764bf2dfdb166dc37a5c3b0e210d29d5f3ab2d33317fd0fdf7b32037f5",
}
# A repeated error signature means the generator or harness is stuck; a novel one is evidence.
STALL_THRESHOLD = 200
BATCH_CHUNK = 100


def run_generator_campaign(
    agent_run: Path | Sequence[Path],
    duration_seconds: int,
    seed: int,
    batch_size: int = 1000,
    campaign_dir: Path | None = None,
) -> dict[str, Any]:
    """Keep executing seeded generator batches against one fresh DBMS instance.

    Several admitted runs may be given for the same DBMS; batches then rotate across their
    generators, so one campaign covers several templates instead of only the newest one.
    """
    if duration_seconds < 1 or batch_size < 1:
        raise ValueError("Campaign duration and batch size must be positive.")

    agent_runs = [agent_run] if isinstance(agent_run, Path) else [Path(path) for path in agent_run]
    if not agent_runs:
        raise ValueError("A campaign needs at least one admitted agent run.")
    agent_runs = [path.resolve() for path in agent_runs]
    run_summaries = [RunStore(path).load_json("run.json", {}) for path in agent_runs]
    declared = {str(summary.get("dbms", "")) for summary in run_summaries}
    if len(declared) != 1 or "" in declared:
        raise ValueError(f"Campaign generators must belong to one DBMS, got {sorted(declared)}.")
    (dbms,) = declared
    if dbms not in DBMS_SPECS:
        raise ValueError(f"Unknown DBMS in agent run: {dbms!r}.")
    image = DBMS_SPECS[dbms].image
    workspaces: list[tuple[Path, Path, str]] = []
    for path in agent_runs:
        workspace = path / "sqlancer-plus-plus"
        source = workspace / GENERATOR_SOURCE
        if not (workspace / "target/sqlancer-2.0.0.jar").is_file() or not source.is_file():
            raise FileNotFoundError(
                f"The successful Agent run {path.name} must contain the built JAR and RecoSQL SQL generator."
            )
        workspaces.append((workspace, source, hashlib.sha256(source.read_bytes()).hexdigest()))
    primary_run, primary_source, primary_hash = agent_runs[0], workspaces[0][1], workspaces[0][2]

    campaign_dir = (campaign_dir or primary_run / "campaign").resolve()
    sql_dir = campaign_dir / "sql"
    sql_dir.mkdir(parents=True, exist_ok=False)
    store = RunStore(campaign_dir)
    start_wall = datetime.now(UTC)
    started = time.monotonic()
    deadline = started + duration_seconds
    agent_qualified_digest = _qualified_image_digest(primary_run)
    expected_digest = QUALIFIED_IMAGE_DIGESTS[dbms]
    manifest: dict[str, Any] = {
        "agent_run": str(primary_run),
        "agent_runs": [str(path) for path in agent_runs],
        "dbms": dbms,
        "oracle": "cross-form WHERE-TLP",
        "image": image,
        "expected_image_digest": expected_digest,
        "agent_qualified_image_digest": agent_qualified_digest,
        "seed": seed,
        "duration_seconds": duration_seconds,
        "batch_size": batch_size,
        "model": run_summaries[0].get("model"),
        "codex_cli": run_summaries[0].get("codex_cli"),
        "reasoning_effort": run_summaries[0].get("reasoning_effort"),
        "generator_source": str(primary_source),
        "generator_sha256": primary_hash,
        "generator_sha256s": [digest for _, _, digest in workspaces],
        "started_at": start_wall.isoformat(),
        "status": "starting",
    }
    store.save_json("manifest.json", manifest)

    cases_path = campaign_dir / "cases.jsonl"
    signals_path = campaign_dir / "signals.jsonl"
    state = CampaignState()
    batch_index = 0
    seen_relations: set[str] = set()
    previous_run_dir = os.environ.get("RECOSQL_RUN_DIR")
    os.environ["RECOSQL_RUN_DIR"] = str(primary_run)
    status = "completed"
    error: str | None = None
    session: EngineSession | None = None

    try:
        if agent_qualified_digest != expected_digest:
            raise RuntimeError(
                "Agent qualification image differs from the frozen campaign image: "
                f"expected {expected_digest}, got {agent_qualified_digest}."
            )
        session = EngineSession(dbms, image, timeout=120).__enter__()
        manifest.update(session.metadata)
        actual_digest = session.metadata.get("image_digest")
        if expected_digest and actual_digest != expected_digest:
            raise RuntimeError(
                f"Image digest changed after Agent qualification: expected {expected_digest}, got {actual_digest}."
            )
        manifest["status"] = "running"
        _apply_capabilities(session, state)
        manifest["form_capabilities"] = {"accepted": sorted(state.accepted), "rejected": state.capability_errors}
        store.save_json("manifest.json", manifest)

        while time.monotonic() < deadline:
            sql_path = sql_dir / f"batch-{batch_index:06d}.sql"
            generator_slot = batch_index % len(workspaces)
            workspace, source, source_hash = workspaces[generator_slot]
            state.active_generator = source_hash[:10]
            batch_seed = seed + batch_index * len(workspaces) + generator_slot
            command = [
                "java",
                "-cp",
                "target/sqlancer-2.0.0.jar",
                "sqlancer.general.recosql.RecoSqlGenerator",
                "--count",
                str(batch_size),
                "--seed",
                str(batch_seed),
                "--output",
                str(sql_path),
            ]
            generated = subprocess.run(
                command,
                cwd=workspace,
                capture_output=True,
                text=True,
                timeout=300,
                check=False,
            )
            if generated.returncode != 0 or not sql_path.is_file():
                # A template that cannot emit this batch must not end the campaign: retire it and let the
                # same batch be produced by the next admitted generator.
                reason = (generated.stderr.strip() or f"exit code {generated.returncode}")[:200]
                state.retired_generators[state.active_generator] = reason
                workspaces.pop(generator_slot)
                sql_path.unlink(missing_ok=True)
                if not workspaces:
                    raise RuntimeError(f"Every admitted generator failed; last one: {reason}.")
                continue
            _append_jsonl(
                campaign_dir / "generator-batches.jsonl",
                {
                    "batch": batch_index,
                    "seed": batch_seed,
                    "agent_run": str(agent_runs[generator_slot]),
                    "generator_sha256": source_hash,
                    "command": command,
                    "sql_file": str(sql_path.relative_to(campaign_dir)),
                    "sql_sha256": _sha256(sql_path),
                },
            )
            _, batch_cases = generated_cases(sql_path.read_text(encoding="utf-8"), expected_count=batch_size)
            batch_relations = [relation for case in batch_cases for relation in setup_relation_names(case.setup_sql)]
            if len(batch_relations) != len(set(batch_relations)):
                raise RuntimeError("Generator reuses a created table name within one batch.")
            reused_relations = seen_relations.intersection(batch_relations)
            if reused_relations:
                # Older templates omit the batch seed from the relation name. Every case drops its own
                # tables, and an undropped table is already an execution_error record, so a name that
                # reappears in a later batch is a rotation artefact to count, not a reason to stop.
                state.counts["relation_reuse"] += len(reused_relations)
            seen_relations.update(batch_relations)
            for offset, case in enumerate(batch_cases):
                case.predicate = expand_predicate(
                    case.predicate, state.predicate_form(batch_index * batch_size + offset)
                )
            if dbms == "duckdb":
                # The DuckDB image is a CLI-only container. Execute BATCH_CHUNK cases
                # in one CLI process to avoid starting a new container for every
                # setup, oracle branch, and cleanup statement.
                for chunk_start in range(0, len(batch_cases), BATCH_CHUNK):
                    if time.monotonic() >= deadline:
                        break
                    chunk = batch_cases[chunk_start : chunk_start + BATCH_CHUNK]
                    try:
                        results = _run_duckdb_batch(session, chunk, state.accepted)
                        case_records = [
                            _case_result(case, item, state.accepted) for case, item in zip(chunk, results, strict=True)
                        ]
                    except Exception:
                        # A batch-level SQL error can hide which case failed.
                        # Replay this small chunk case-by-case to retain exact
                        # error attribution.
                        case_records = [
                            _run_case(
                                session,
                                case,
                                batch_index * batch_size + chunk_start + offset,
                                batch_seed,
                                state.accepted,
                            )
                            for offset, case in enumerate(chunk)
                        ]
                    for offset, (case, case_record) in enumerate(zip(chunk, case_records, strict=True)):
                        _record_case(
                            session,
                            campaign_dir,
                            cases_path,
                            signals_path,
                            case,
                            case_record,
                            batch_index * batch_size + chunk_start + offset,
                            chunk_start + offset,
                            batch_index,
                            batch_seed,
                            str(sql_path.relative_to(campaign_dir)),
                            state,
                            dbms,
                            image,
                        )
                        session = _revive(session, dbms, image, state)
            else:
                for case_offset, case in enumerate(batch_cases):
                    if time.monotonic() >= deadline:
                        break
                    case_record = _run_case(
                        session, case, batch_index * batch_size + case_offset, batch_seed, state.accepted
                    )
                    _record_case(
                        session,
                        campaign_dir,
                        cases_path,
                        signals_path,
                        case,
                        case_record,
                        batch_index * batch_size + case_offset,
                        case_offset,
                        batch_index,
                        batch_seed,
                        str(sql_path.relative_to(campaign_dir)),
                        state,
                        dbms,
                        image,
                    )
                    session = _revive(session, dbms, image, state)

            batch_index += 1
            manifest.update(
                status="running",
                counts=state.counts.copy(),
                distinct_error_signatures=len(state.error_signatures),
                signals=state.counts["signals"],
                batches=batch_index,
                generators_live=len(workspaces),
                retired_generators=dict(state.retired_generators),
                elapsed_seconds=round(time.monotonic() - started, 3),
                heartbeat_at=datetime.now(UTC).isoformat(),
            )
            store.save_json("progress.json", manifest)
            if state.stalled:
                raise RuntimeError(state.stalled)
    except KeyboardInterrupt:
        status = "interrupted"
        error = "KeyboardInterrupt"
    except Exception as exc:
        status = "failed"
        error = str(exc)
    finally:
        if session is not None:
            session.__exit__(None, None, None)
        orphan_cleanup = cleanup_run_containers(primary_run.name)
        if previous_run_dir is None:
            os.environ.pop("RECOSQL_RUN_DIR", None)
        else:
            os.environ["RECOSQL_RUN_DIR"] = previous_run_dir

    result = {
        **manifest,
        "status": status,
        "error": error,
        "counts": state.counts,
        "error_signatures": dict(state.error_signatures.most_common()),
        "unsupported_branches": dict(state.unsupported_branches.most_common()),
        "oracle_coverage": dict(state.checks_applied.most_common()),
        "generator_cases": dict(state.generator_cases.most_common()),
        "retired_generators": state.retired_generators,
        "batches": batch_index,
        "started_at": start_wall.isoformat(),
        "completed_at": datetime.now(UTC).isoformat(),
        "elapsed_seconds": round(time.monotonic() - started, 3),
        "cases_file": str(cases_path),
        "signals_file": str(signals_path),
        "orphan_cleanup": orphan_cleanup,
    }
    store.save_json("results.json", result)
    return result


def run_full_campaign(
    project_dir: Path,
    task: str,
    dbms_names: list[str],
    repetitions: int,
    duration_seconds: int,
    seed_base: int,
    batch_size: int,
) -> Path:
    """Run independent Agent construction and timed SQL campaigns for each cell."""
    from agent.runner import run_agent

    if repetitions < 1 or duration_seconds < 1 or batch_size < 1:
        raise ValueError("Repetitions, duration, and batch size must be positive.")
    project_dir = project_dir.resolve()
    campaign_id = "campaign-" + datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    matrix_dir = project_dir / "output" / campaign_id
    matrix_dir.mkdir(parents=True, exist_ok=False)
    store = RunStore(matrix_dir)
    matrix: dict[str, Any] = {
        "campaign_id": campaign_id,
        "dbms": dbms_names,
        "oracle": "cross-form WHERE-TLP",
        "repetitions": repetitions,
        "duration_seconds_per_run": duration_seconds,
        "seed_base": seed_base,
        "batch_size": batch_size,
        "model": "gpt-6-luna",
        "reasoning_effort": "xhigh",
        "codex_cli": "@openai/codex@0.161.0",
        "image_digests": QUALIFIED_IMAGE_DIGESTS,
        "status": "running",
        "runs": [],
        "started_at": datetime.now(UTC).isoformat(),
    }
    store.save_json("campaign.json", matrix)

    for dbms in dbms_names:
        for repetition in range(1, repetitions + 1):
            run_seed = seed_base + repetition - 1
            runs_dir = project_dir / "output"
            prior_runs = {path.name for path in runs_dir.iterdir() if path.is_dir()}
            row: dict[str, Any] = {
                "dbms": dbms,
                "repetition": repetition,
                "seed": run_seed,
                "image": DBMS_SPECS[dbms].image,
                "oracle": "cross-form WHERE-TLP",
                "status": "agent_running",
                "started_at": datetime.now(UTC).isoformat(),
            }
            matrix["runs"].append(row)
            store.save_json("campaign.json", matrix)
            try:
                agent_run = run_agent(project_dir, demo=False, task=task, dbms=dbms)
                row["agent_run"] = str(agent_run)
                agent_summary = RunStore(agent_run).load_json("run.json", {})
                row["agent_status"] = agent_summary.get("status")
                if row["agent_status"] != "passed":
                    row.update(status="failed", error="Agent exploration or initial validation failed.")
                    continue
                successful_tools = set(agent_summary.get("successful_tool_calls", []))
                required_tools = {"search", "read", "execute", "fold", "combine"}
                missing_tools = sorted(required_tools - successful_tools)
                row["successful_mcp_tools"] = sorted(successful_tools)
                if missing_tools:
                    row.update(status="failed", error=f"Required MCP tools did not all succeed: {missing_tools}.")
                    continue
                row["status"] = "campaign_running"
                store.save_json("campaign.json", matrix)
                result = run_generator_campaign(agent_run, duration_seconds, run_seed, batch_size)
                row["campaign"] = result
                row["status"] = result["status"]
                RunStore(agent_run).update_json(
                    "run.json", lambda value, campaign_result=result: {**value, "campaign": campaign_result}
                )
            except KeyboardInterrupt:
                row.update(status="interrupted", error="KeyboardInterrupt")
                candidates = [path for path in runs_dir.iterdir() if path.is_dir() and path.name not in prior_runs]
                if len(candidates) == 1:
                    row["agent_run"] = str(candidates[0])
                    row["agent_status"] = RunStore(candidates[0]).load_json("run.json", {}).get("status")
                matrix["status"] = "interrupted"
                matrix["completed_at"] = datetime.now(UTC).isoformat()
                store.save_json("campaign.json", matrix)
                raise
            except Exception as exc:
                row.update(status="failed", error=f"{type(exc).__name__}: {exc}")
                candidates = [path for path in runs_dir.iterdir() if path.is_dir() and path.name not in prior_runs]
                if len(candidates) == 1:
                    row["agent_run"] = str(candidates[0])
                    row["agent_status"] = RunStore(candidates[0]).load_json("run.json", {}).get("status")
            finally:
                row["completed_at"] = datetime.now(UTC).isoformat()
                store.save_json("campaign.json", matrix)
            if row["status"] == "interrupted":
                matrix["status"] = "interrupted"
                matrix["completed_at"] = datetime.now(UTC).isoformat()
                store.save_json("campaign.json", matrix)
                return matrix_dir

    matrix["status"] = (
        "passed" if matrix["runs"] and all(run["status"] == "completed" for run in matrix["runs"]) else "incomplete"
    )
    matrix["completed_at"] = datetime.now(UTC).isoformat()
    store.save_json("campaign.json", matrix)
    return matrix_dir


def discover_admitted_runs(output_dir: Path) -> dict[str, list[Path]]:
    """Return every passed Agent run with a built generator per DBMS, newest first.

    Keeping the whole admitted set lets one campaign rotate across several templates; the
    newest run stays first so single-generator callers keep the previous behaviour.
    """
    eligible: dict[str, list[tuple[str, str, Path]]] = {}
    for summary_path in sorted(output_dir.glob("*/run.json")):
        agent_run = summary_path.parent
        summary = RunStore(agent_run).load_json("run.json", {})
        dbms = str(summary.get("dbms", ""))
        if summary.get("status") != "passed" or dbms not in DBMS_SPECS:
            continue
        workspace = agent_run / "sqlancer-plus-plus"
        source = workspace / GENERATOR_SOURCE
        if not source.is_file() or not (workspace / "target/sqlancer-2.0.0.jar").is_file():
            continue
        digest = hashlib.sha256(source.read_bytes()).hexdigest()
        key = f"{summary.get('created_at') or ''}:{agent_run.name}"
        eligible.setdefault(dbms, []).append((key, digest, agent_run))
    admitted: dict[str, list[Path]] = {}
    for dbms, entries in eligible.items():
        seen: set[str] = set()
        runs: list[Path] = []
        for _, digest, agent_run in sorted(entries, reverse=True):
            if digest in seen:
                continue
            seen.add(digest)
            runs.append(agent_run)
        admitted[dbms] = runs
    return admitted


def run_cross_form_scan(
    project_dir: Path,
    minutes: float,
    seed: int,
    batch_size: int,
    dbms_names: list[str] | None = None,
    output_dir: Path | None = None,
) -> Path:
    """Replay every admitted generator under the cross-form oracle without calling Codex."""
    project_dir = project_dir.resolve()
    scan_id = "cross-form-" + datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ")
    scan_dir = (output_dir / scan_id) if output_dir else project_dir / "output" / scan_id
    scan_dir.mkdir(parents=True, exist_ok=False)
    store = RunStore(scan_dir)
    admitted = discover_admitted_runs(project_dir / "output")
    selected = dbms_names or list(admitted)
    matrix: dict[str, Any] = {
        "scan_id": scan_id,
        "oracle": "cross-form WHERE-TLP",
        "minutes_per_dbms": minutes,
        "seed": seed,
        "batch_size": batch_size,
        "admitted_runs": {dbms: [str(path) for path in paths] for dbms, paths in admitted.items()},
        "selected": selected,
        "started_at": datetime.now(UTC).isoformat(),
        "runs": [],
    }
    store.save_json("scan.json", matrix)
    for dbms in selected:
        agent_runs = admitted.get(dbms) or []
        if not agent_runs:
            matrix["runs"].append({"dbms": dbms, "status": "failed", "error": "No admitted generator run."})
            store.save_json("scan.json", matrix)
            continue
        result = run_generator_campaign(agent_runs, int(minutes * 60), seed, batch_size, campaign_dir=scan_dir / dbms)
        matrix["runs"].append(
            {
                "dbms": dbms,
                "agent_run": str(agent_runs[0]),
                "agent_runs": [str(path) for path in agent_runs],
                "status": result["status"],
                "error": result.get("error"),
                "counts": result["counts"],
                "generator_cases": result.get("generator_cases", {}),
                "distinct_error_signatures": len(result.get("error_signatures", {})),
                "elapsed_seconds": result["elapsed_seconds"],
                "signals_file": result["signals_file"],
            }
        )
        store.save_json("scan.json", matrix)
    matrix["completed_at"] = datetime.now(UTC).isoformat()
    store.save_json("scan.json", matrix)
    return scan_dir


@dataclass
class CampaignState:
    """Counters and error triage shared by every case in one campaign."""

    counts: dict[str, int] = field(
        default_factory=lambda: {
            "cases": 0,
            "passed": 0,
            "violations": 0,
            "confirmed_violations": 0,
            "execution_errors": 0,
            "signals": 0,
            "uncovered_cases": 0,
            "inconclusive": 0,
            "relation_reuse": 0,
        }
    )
    error_signatures: Counter[str] = field(default_factory=Counter)
    unsupported_branches: Counter[str] = field(default_factory=Counter)
    checks_applied: Counter[str] = field(default_factory=Counter)
    generator_cases: Counter[str] = field(default_factory=Counter)
    retired_generators: dict[str, str] = field(default_factory=dict)
    active_generator: str = ""
    accepted: set[str] = field(default_factory=set)
    capability_errors: dict[str, str] = field(default_factory=dict)
    repeated_signature: str | None = None
    repeated_count: int = 0
    stalled: str | None = None

    def predicate_form(self, case_index: int) -> str:
        """Rotate each case through the predicate rewrites this engine can parse."""
        forms = predicate_forms(self.accepted)
        return forms[case_index % len(forms)]


def _branch_forms(case: GeneratedCase, accepted: set[str] | None = None) -> dict[str, dict[str, str]]:
    """Return the partition branches to execute, skipping forms the engine rejects.

    Both families are derived from `case.predicate` here, so the two sides of every comparison
    provably partition the same expression.
    """
    forms = {
        "istest": {truth: istest_query(case.base_query, case.predicate, truth) for truth in TRUTHS},
        "canonical": canonical_queries(case.base_query, case.predicate),
    }
    if accepted is None:
        return forms
    return {
        form: {truth: sql for truth, sql in branches.items() if f"{form}_{truth}" in accepted}
        for form, branches in forms.items()
    }


def _ordered_branches(case: GeneratedCase, accepted: set[str] | None = None) -> list[tuple[str, str, str]]:
    """List the partition branches in a deterministic order shared by both execution paths."""
    return [
        (form, truth, sql)
        for form, branches in _branch_forms(case, accepted).items()
        for truth, sql in branches.items()
    ]


def _evaluate(session: EngineSession, case: GeneratedCase, accepted: set[str] | None = None) -> dict[str, Any]:
    """Execute the original relation and both partition forms, tolerating unsupported branches."""
    branch_errors: dict[str, str] = {}
    bags: dict[str, dict[str, Counter[str]]] = {}
    original_rows = session.execute(f"SELECT * FROM ({case.base_query}) AS _recosql_rows", translate_branches=False)
    for form, truth, sql in _ordered_branches(case, accepted):
        bags.setdefault(form, {})
        try:
            bags[form][truth] = _row_bag(session.execute(sql, translate_branches=False))
        except Exception as exc:
            branch_errors[f"{form}_{truth}"] = f"{type(exc).__name__}: {exc}"
    verdict = classify(_row_bag(original_rows), bags, branch_errors)
    # A dialect without IS UNKNOWN leaves a branch untested; that is coverage, not a failed case.
    if not any(bags.get(form) for form in FORMS):
        verdict["outcome"] = "error"
        verdict["error"] = "No partition branch was executable on this engine."
    return verdict


def _run_case(
    session: EngineSession, case: GeneratedCase, case_index: int, seed: int, accepted: set[str] | None = None
) -> dict[str, Any]:
    started = time.monotonic()
    record: dict[str, Any] = {
        "case_index": case_index,
        "seed": seed,
        "outcome": "execution_error",
        "error": None,
    }
    snapshot_started = False
    relations = setup_relation_parts(case.setup_sql)
    try:
        for sql in case.setup_sql:
            for statement in setup_statements(sql):
                session.execute(statement)
        session.begin_snapshot()
        snapshot_started = True
        record.update(_evaluate(session, case, accepted))
    except Exception as exc:
        record["outcome"] = "execution_error"
        record["error"] = f"{type(exc).__name__}: {exc}"
    finally:
        if snapshot_started:
            try:
                if record.get("branch_errors"):
                    session.abort_snapshot()
                else:
                    session.finish_snapshot()
            except Exception as exc:
                record["snapshot_finish_error"] = f"{type(exc).__name__}: {exc}"
        cleanup_errors = []
        for parts in reversed(relations):
            try:
                session.execute(f"DROP TABLE IF EXISTS {_quote_relation(session.dbms, parts)}")
            except Exception as exc:
                cleanup_errors.append(f"{'.'.join(parts)}: {type(exc).__name__}: {exc}")
        if cleanup_errors:
            record["cleanup_errors"] = cleanup_errors
            prior_error = record.get("error")
            cleanup_error = "Failed to remove generated test tables: " + "; ".join(cleanup_errors)
            record["error"] = f"{prior_error}; {cleanup_error}" if prior_error else cleanup_error
            if record["outcome"] not in {"violation"}:
                record["outcome"] = "execution_error"
        record["elapsed_seconds"] = round(time.monotonic() - started, 6)
    return record


def _run_duckdb_batch(
    session: EngineSession, cases: list[GeneratedCase], accepted: set[str] | None = None
) -> list[dict[str, Any]]:
    """Execute isolated DuckDB cases through one CLI container invocation."""
    prefix = f"__RECOSQL_{uuid.uuid4().hex}_"
    branch_count = len(_ordered_branches(cases[0], accepted))
    script: list[str] = []
    boundaries: dict[str, tuple[int, str]] = {}
    result_markers: dict[str, tuple[int, int]] = {}
    for case_index, case in enumerate(cases):
        start_marker = f"{prefix}START_{case_index}__"
        end_marker = f"{prefix}END_{case_index}__"
        boundaries[start_marker] = (case_index, "start")
        boundaries[end_marker] = (case_index, "end")
        script.append(f"SELECT '{start_marker}', epoch_us(now());")
        script.extend(f"{statement.rstrip().removesuffix(';')};" for statement in case.setup_sql)
        queries = [
            f"SELECT * FROM ({case.base_query}) AS _recosql_rows",
            *(sql for _form, _truth, sql in _ordered_branches(case, accepted)),
        ]
        for query_index, query in enumerate(queries):
            marker = f"{prefix}RESULT_{case_index}_{query_index}__"
            result_markers[marker] = (case_index, query_index)
            script.append(f"SELECT '{marker}';")
            script.append(f"{query.rstrip().removesuffix(';')};")
        for parts in reversed(setup_relation_parts(case.setup_sql)):
            relation = _quote_relation(session.dbms, parts)
            script.append(f"DROP TABLE IF EXISTS {relation};")
        script.append(f"SELECT '{end_marker}', epoch_us(now());")

    started_at: list[int | None] = [None] * len(cases)
    ended_at: list[int | None] = [None] * len(cases)
    outputs: list[list[list[list[str]]]] = [[[] for _ in range(branch_count + 1)] for _ in cases]
    seen_results: set[str] = set()
    active_result: tuple[int, int] | None = None
    rows = session.execute_duckdb_script("\n".join(script) + "\n")
    for row in rows:
        marker = row[0] if row else ""
        boundary = boundaries.get(marker)
        if boundary is not None and len(row) == 2:
            case_index, phase = boundary
            timestamp = int(row[1])
            if phase == "start":
                started_at[case_index] = timestamp
            else:
                ended_at[case_index] = timestamp
            active_result = None
            continue
        result = result_markers.get(marker)
        if result is not None and len(row) == 1:
            active_result = result
            seen_results.add(marker)
            continue
        if active_result is not None:
            case_index, query_index = active_result
            outputs[case_index][query_index].append(row)

    if len(seen_results) != len(result_markers) or any(value is None for value in started_at + ended_at):
        raise RuntimeError("DuckDB did not return all case framing markers.")
    results = []
    for index, case_outputs in enumerate(outputs):
        elapsed = max(0, (ended_at[index] or 0) - (started_at[index] or 0)) / 1_000_000
        results.append({"query_rows": case_outputs, "elapsed_seconds": elapsed})
    return results


def _case_result(case: GeneratedCase, result: dict[str, Any], accepted: set[str] | None = None) -> dict[str, Any]:
    query_rows = result["query_rows"]
    bags: dict[str, dict[str, Counter[str]]] = {}
    for (form, truth, _sql), rows in zip(_ordered_branches(case, accepted), query_rows[1:], strict=True):
        bags.setdefault(form, {})[truth] = _row_bag(rows)
    verdict = classify(_row_bag(query_rows[0]), bags, {})
    verdict["elapsed_seconds"] = round(float(result["elapsed_seconds"]), 6)
    return verdict


def _record_case(
    session: EngineSession,
    campaign_dir: Path,
    cases_path: Path,
    signals_path: Path,
    case: GeneratedCase,
    case_record: dict[str, Any],
    case_index: int,
    case_offset: int,
    batch_index: int,
    seed: int,
    sql_file: str,
    state: CampaignState,
    dbms: str,
    image: str,
) -> None:
    case_record.update(
        case_index=case_index,
        batch=batch_index,
        batch_case_offset=case_offset,
        generator_seed=seed,
        sql_file=sql_file,
        predicate=case.predicate,
        predicate_form=state.predicate_form(case_index),
        generator=state.active_generator,
    )
    state.counts["cases"] += 1
    state.generator_cases[state.active_generator] += 1
    for branch in case_record.get("unsupported_branches", []):
        state.unsupported_branches[branch] += 1
    for check in case_record.get("checks_applied", []):
        state.checks_applied[check] += 1
    outcome = case_record["outcome"]
    if outcome == "inconclusive":
        state.counts["inconclusive"] += 1
        state.counts["uncovered_cases"] += 1
        state.repeated_signature, state.repeated_count = None, 0
        _append_jsonl(cases_path, case_record)
        return
    if outcome == "passed":
        state.counts["passed"] += 1
        checks = case_record.get("checks_applied", [])
        if len(checks) < 5:
            state.counts["uncovered_cases"] += 1
        state.repeated_signature, state.repeated_count = None, 0
        _append_jsonl(cases_path, case_record)
        return
    if outcome == "violation":
        state.counts["violations"] += 1
        fresh = _fresh_process_replay(dbms, image, case, state.accepted)
        case_record["fresh_process_replay"] = fresh
        case_record["confirmed"] = fresh.get("outcome") == "violation"
        if case_record["confirmed"]:
            state.counts["confirmed_violations"] += 1
            _write_signal(campaign_dir, signals_path, case_record, case, state)
        _append_jsonl(cases_path, case_record)
        return
    state.counts["execution_errors"] += 1
    signature = _error_signature(
        "; ".join(filter(None, [case_record.get("error"), *case_record.get("branch_errors", {}).values()]))
    )
    state.error_signatures[signature] += 1
    if signature == state.repeated_signature:
        state.repeated_count += 1
    else:
        state.repeated_signature, state.repeated_count = signature, 1
    if state.error_signatures[signature] == 1:
        _write_signal(campaign_dir, signals_path, case_record, case, state, kind="error")
    if state.repeated_count >= STALL_THRESHOLD:
        state.stalled = (
            f"{state.repeated_count} consecutive cases share the execution error signature: {state.repeated_signature}"
        )
    _append_jsonl(cases_path, case_record)


def _fresh_process_replay(dbms: str, image: str, case: GeneratedCase, accepted: set[str]) -> dict[str, Any]:
    """Re-run a violating case in a new container; an in-session replay proves nothing."""
    record: dict[str, Any] = {"outcome": "execution_error", "error": None}
    try:
        with EngineSession(dbms, image, timeout=120) as session:
            for sql in case.setup_sql:
                for statement in setup_statements(sql):
                    session.execute(statement)
            record.update(_evaluate(session, case, accepted))
    except Exception as exc:
        record["error"] = f"{type(exc).__name__}: {exc}"
    return record


def _revive(session: EngineSession, dbms: str, image: str, state: CampaignState) -> EngineSession:
    """Replace the container after the DBMS process itself disappeared."""
    if not _session_is_dead(state, session):
        return session
    session.__exit__(None, None, None)
    restarted = EngineSession(dbms, image, timeout=120).__enter__()
    _apply_capabilities(restarted, state)
    return restarted


def _apply_capabilities(session: EngineSession, state: CampaignState) -> None:
    """Record the branches this engine parses, then clear the transaction the probe aborted.

    MonetDB runs every statement inside an implicit transaction, so the deliberately unsupported probe
    statements would otherwise fail all later statements of the first case.
    """
    state.accepted, state.capability_errors = probe_forms(lambda sql: session.execute(sql, translate_branches=False))
    try:
        session.abort_snapshot()
    except Exception:
        pass


def _session_is_dead(state: CampaignState, session: EngineSession) -> bool:
    if session.dbms == "duckdb" or state.repeated_count < 3:
        return False
    text = state.repeated_signature or ""
    if not any(token in text for token in ("connection", "server closed", "gone away", "no such container", "reset")):
        return False
    try:
        session.execute("SELECT 1")
        return False
    except Exception:
        return True


def _error_signature(text: str) -> str:
    normalized = re.sub(r"\d+", "N", text or "unknown execution error")
    normalized = re.sub(r"0x[0-9a-fA-F]+", "ADDR", normalized)
    # Generated relation names mix a random alphabetic suffix with a case index, so digits alone
    # leave one signature per case and defeat both deduplication and the stall policy.
    normalized = re.sub(r"recosql_[A-Za-z0-9_]+", "recosql_RELATION", normalized)
    return re.sub(r"\s+", " ", normalized).strip()[:240]


def _quote_relation(dbms: str, parts: list[str]) -> str:
    """Quote generated relation identifiers for the DBMS cleanup statement."""
    quote = "`" if dbms == "tidb" else '"'
    escaped = [part.replace(quote, quote * 2) for part in parts]
    return ".".join(f"{quote}{part}{quote}" for part in escaped)


def _write_signal(
    campaign_dir: Path,
    signals_path: Path,
    record: dict[str, Any],
    case: GeneratedCase,
    state: CampaignState,
    kind: str = "violation",
) -> None:
    signal_id = f"{kind}-case-{record['case_index']:08d}"
    sql_path = campaign_dir / "signals" / f"{signal_id}.sql"
    sql_path.parent.mkdir(parents=True, exist_ok=True)
    canonical = canonical_queries(case.base_query, case.predicate)
    statements = [
        *case.setup_sql,
        case.base_query,
        *case.partition_queries.values(),
        *canonical.values(),
    ]
    sql_path.write_text(";\n".join(statement.rstrip().removesuffix(";") for statement in statements) + ";\n")
    classifications = {
        "istest_union_mismatch": "IS-test partition bag differs from the unpartitioned relation.",
        "canonical_union_mismatch": "SQLancer canonical partition bag differs from the unpartitioned relation.",
        "error": "Execution error signature; triage as a possible crash or internal error.",
    }
    findings = record.get("findings", [])
    classification = (
        "; ".join(classifications.get(finding, f"{finding} between TLP partition forms.") for finding in findings)
        if findings
        else classifications[kind]
    )
    state.counts["signals"] += 1
    _append_jsonl(
        signals_path,
        {
            "signal_id": signal_id,
            "kind": kind,
            "case_index": record["case_index"],
            "sql_file": str(sql_path.relative_to(campaign_dir)),
            "findings": findings,
            "row_counts": record.get("row_counts", {}),
            "branch_errors": record.get("branch_errors", {}),
            "error": record.get("error"),
            "confirmed_by_fresh_process": record.get("confirmed", False),
            "classification": classification,
        },
    )


def _qualified_image_digest(agent_run: Path) -> str | None:
    path = agent_run / "generated-sql-execution.json"
    if not path.is_file():
        return None
    return RunStore(agent_run).load_json("generated-sql-execution.json", {}).get("image_digest")


def _append_jsonl(path: Path, value: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as file:
        file.write(json.dumps(value, ensure_ascii=False, default=str) + "\n")
        file.flush()


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()
