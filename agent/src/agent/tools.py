"""Logged RecoSQL actions with validation before template admission."""

from __future__ import annotations

import hashlib
import json
import os
import re
from collections.abc import Awaitable, Callable
from graphlib import CycleError, TopologicalSorter
from pathlib import Path
from typing import Any

from agent.config import db_image, env_bool, normalize_dbms
from agent.docker import execute_dbms, run_tlp_test
from agent.providers import page_portion, read_page, search
from agent.sql import template_test
from agent.store import RunStore, get_store


def _call(name: str, arguments: dict[str, Any], operation: Callable[[RunStore, int], dict[str, Any]]) -> dict[str, Any]:
    store = get_store()
    action = store.take_action(name)
    if action is None:
        result = {"error": "The RecoSQL 32-action budget is exhausted.", "stop": True}
    else:
        try:
            result = operation(store, action)
        except Exception as exc:
            result = {"error": f"{name} failed: {exc}"}
    store.record(name, arguments, result, action)
    return result


async def _call_async(
    name: str,
    arguments: dict[str, Any],
    operation: Callable[[RunStore, int], Awaitable[dict[str, Any]]],
) -> dict[str, Any]:
    store = get_store()
    action = store.take_action(name)
    if action is None:
        result = {"error": "The RecoSQL 32-action budget is exhausted.", "stop": True}
    else:
        try:
            result = await operation(store, action)
        except Exception as exc:
            result = {"error": f"{name} failed: {exc}"}
    store.record(name, arguments, result, action)
    return result


def search_tool(
    query: str, official_domains: list[str] | None = None, version_hint: str | None = None
) -> dict[str, Any]:
    def operation(store: RunStore, _action: int) -> dict[str, Any]:
        result = search(query, official_domains, version_hint, env_bool("RECOSQL_DEMO"))
        for item in result.get("items", []):
            if item.get("url"):
                store.save_json(f"sources/search-{_digest(item['url'])}.json", item)
        return result

    return _call(
        "search", {"query": query, "official_domains": official_domains, "version_hint": version_hint}, operation
    )


async def read_tool(url: str, offset: int = 0, max_chars: int = 24000) -> dict[str, Any]:
    async def operation(store: RunStore, _action: int) -> dict[str, Any]:
        metadata_path = f"sources/page-{_digest(url)}.json"
        metadata = store.load_json(metadata_path)
        if metadata:
            content = (store.root / "sources" / f"{metadata['content_hash']}.md").read_text(encoding="utf-8")
            return page_portion(url, content, offset, max_chars, metadata["browser_status"])
        result = await read_page(url, offset, max_chars, env_bool("RECOSQL_DEMO"))
        content = result.pop("_full_markdown", None)
        if content is not None:
            source_dir = store.root / "sources"
            source_dir.mkdir(exist_ok=True)
            (source_dir / f"{result['content_hash']}.md").write_text(content, encoding="utf-8")
            store.save_json(
                metadata_path, {key: result[key] for key in ("url", "content_hash", "browser_status", "characters")}
            )
        return result

    return await _call_async("read", {"url": url, "offset": offset, "max_chars": max_chars}, operation)


def execute_tool(dbms: str, pinned_image: str, sql_sequence: list[str], timeout_seconds: int = 60) -> dict[str, Any]:
    def operation(_store: RunStore, _action: int) -> dict[str, Any]:
        selected = normalize_dbms()
        requested = normalize_dbms(dbms)
        if requested != selected:
            return {"error": f"This run targets {selected!r}; probes cannot change it to {requested!r}."}
        if pinned_image and pinned_image != db_image(selected):
            return {"error": f"This run is pinned to {db_image(selected)!r}; probes cannot change its DBMS image."}
        return execute_dbms(sql_sequence, selected, db_image(selected), timeout_seconds)

    return _call(
        "execute",
        {"dbms": dbms, "pinned_image": pinned_image, "sql_sequence": sql_sequence, "timeout_seconds": timeout_seconds},
        operation,
    )


def fold_tool(
    reason: str,
    episodic: dict[str, Any],
    working: dict[str, Any],
    tool: dict[str, Any],
    evidence_refs: list[str] | None = None,
) -> dict[str, Any]:
    def operation(store: RunStore, action: int) -> dict[str, Any]:
        if not reason.strip() or not all(isinstance(value, dict) for value in (episodic, working, tool)):
            return {"accepted": False, "error": "Provide a reason and three JSON memory objects."}
        if evidence_refs is not None and not all(isinstance(ref, str) for ref in evidence_refs):
            return {"accepted": False, "error": "evidence_refs must contain strings."}
        checkpoint = {
            "reason": reason,
            "episodic": episodic,
            "working": working,
            "tool": tool,
            "evidence_refs": evidence_refs or [],
            "action": action,
        }
        path = store.save_json(f"checkpoints/fold-{action:02d}.json", checkpoint)
        store.update_json(
            "checkpoint.json", lambda previous: checkpoint if not previous or previous["action"] < action else previous
        )
        return {
            "accepted": True,
            "path": str(path.relative_to(store.root)),
            "checkpoint": checkpoint,
            "next_step": "The controller will start a fresh Codex session from this checkpoint and the current bank.",
        }

    return _call(
        "fold",
        {"reason": reason, "episodic": episodic, "working": working, "tool": tool, "evidence_refs": evidence_refs},
        operation,
    )


def combine_tool(
    feature_contracts: list[dict[str, Any]],
    sketch: str,
    bindings: dict[str, dict[str, Any]],
    dependency_edges: list[dict[str, str]],
    setup_requirements: list[str],
    oracle: dict[str, Any],
    testing: dict[str, Any],
    source_refs: list[str] | None = None,
) -> dict[str, Any]:
    arguments = {
        "feature_contracts": feature_contracts,
        "sketch": sketch,
        "bindings": bindings,
        "dependency_edges": dependency_edges,
        "setup_requirements": setup_requirements,
        "oracle": oracle,
        "testing": testing,
        "source_refs": source_refs,
    }
    return _call("combine", arguments, lambda store, _action: _combine(store, arguments))


def _combine(store: RunStore, arguments: dict[str, Any]) -> dict[str, Any]:
    contracts_list = arguments["feature_contracts"]
    sketch, bindings = arguments["sketch"], arguments["bindings"]
    edges, oracle, testing = arguments["dependency_edges"], arguments["oracle"], arguments["testing"]
    diagnostics: list[str] = []
    holes = set(re.findall(r"\{\{\s*([\w.-]+)\s*\}\}", sketch))
    if not holes or holes != set(bindings):
        diagnostics.append("Sketch must have holes with exactly matching typed bindings.")
    for name, binding in bindings.items():
        if not isinstance(binding, dict) or any(
            not isinstance(binding.get(field), str) or not binding[field].strip()
            for field in ("expression", "type", "supplier")
        ):
            diagnostics.append(f"Binding {name!r} requires nonempty expression, type, and supplier strings.")
    contracts: dict[str, dict[str, Any]] = {}
    for contract in contracts_list:
        if not isinstance(contract, dict) or any(
            not isinstance(contract.get(field), str) or not contract[field].strip()
            for field in ("id", "input_type", "output_type")
        ):
            diagnostics.append("Every feature contract requires id, input_type, and output_type strings.")
            continue
        if contract["id"] in contracts:
            diagnostics.append(f"Duplicate feature contract id: {contract['id']!r}.")
        contracts[contract["id"]] = contract
    if not contracts:
        diagnostics.append("At least one feature contract is required.")
    graph: dict[str, set[str]] = {name: set() for name in contracts}
    for edge in edges:
        if not isinstance(edge, dict):
            diagnostics.append("Dependency edges must be objects.")
            continue
        source, target = edge.get("from"), edge.get("to")
        if source not in contracts or target not in contracts:
            diagnostics.append(f"Unknown dependency contract: {source!r} -> {target!r}.")
        else:
            graph[target].add(source)
            if _type_name(contracts[source]["output_type"]) != _type_name(contracts[target]["input_type"]):
                diagnostics.append(f"Type mismatch on {source} -> {target}.")
    try:
        tuple(TopologicalSorter(graph).static_order())
    except CycleError:
        diagnostics.append("Feature dependencies contain a cycle.")
    if not isinstance(oracle, dict):
        oracle = {}
    if str(oracle.get("kind", oracle.get("name", ""))).upper() != "TLP":
        diagnostics.append("The bundled oracle must explicitly declare kind/name TLP.")
    if _type_name(oracle.get("boundary", "")).replace("_", " ") != "outer relation":
        diagnostics.append("The bundled TLP oracle requires the outer relation boundary.")
    for field in ("deterministic", "stable_snapshot", "bag_semantics"):
        if oracle.get(field) is not True:
            diagnostics.append(f"Oracle contract requires {field}=true.")
    if not isinstance(testing, dict):
        testing = {}
    if not isinstance(testing.get("base_query"), str) or not testing["base_query"].strip():
        diagnostics.append(
            "testing.base_query is required and must be one SELECT matching the resolved sketch before its outer WHERE."
        )
    if not isinstance(testing.get("predicate"), str) or not testing["predicate"].strip():
        diagnostics.append("testing.predicate is required and must match the sketch's outer WHERE predicate.")
    if not isinstance(testing.get("setup_sql", []), list) or not all(
        isinstance(sql, str) for sql in testing.get("setup_sql", [])
    ):
        diagnostics.append("testing.setup_sql must be a list of SQL strings.")
    if not all(isinstance(item, str) for item in arguments["setup_requirements"]):
        diagnostics.append("setup_requirements must contain strings.")
    refs = arguments["source_refs"]
    if not refs or not all(
        isinstance(ref, str) and store.load_json(f"sources/page-{_digest(ref)}.json") for ref in refs
    ):
        diagnostics.append("source_refs must refer to documentation already retrieved with read.")
    if diagnostics:
        return {"eligibility": False, "diagnostics": diagnostics}

    resolved = sketch
    for name, binding in bindings.items():
        resolved = re.sub(
            r"\{\{\s*" + re.escape(name) + r"\s*\}\}", lambda _match, value=binding["expression"]: value, resolved
        )
    try:
        actual_testing = template_test(resolved, testing)
    except Exception as exc:
        return {"eligibility": False, "diagnostics": [str(exc)]}
    selected = normalize_dbms()
    validation = run_tlp_test(actual_testing, db_image(selected), dbms=selected)
    findings = list(validation.get("findings") or [])
    if findings:
        # A partition mismatch is evidence about the DBMS, not a defective template.
        # Discarding it here would silently delete the campaign's only bug signal.
        candidate = {
            "template_sketch": resolved,
            "testing": actual_testing,
            "dbms": selected,
            "findings": findings,
            "row_counts": validation.get("row_counts", {}),
            "branch_errors": validation.get("branch_errors", {}),
            "source_refs": refs,
        }
        store.update_json("candidates.json", lambda items: [*items, candidate], [])
        return {
            "eligibility": False,
            "bug_candidate": True,
            "diagnostics": [
                "The DBMS partitions this query inconsistently: "
                + ", ".join(findings)
                + ". Kept in candidates.json; keep the interaction as-is instead of simplifying the query.",
            ],
            "validation": validation,
        }
    if validation.get("passed") is not True:
        return {
            "eligibility": False,
            "diagnostics": [f"SQL/TLP validation failed: {validation.get('error')}"],
            "validation": validation,
        }
    normalized = {**arguments, "resolved_sql": resolved, "testing": actual_testing}
    signature = hashlib.sha256(json.dumps(normalized, sort_keys=True, ensure_ascii=False).encode()).hexdigest()[:16]
    template = {
        "template_id": f"recosql-{signature}",
        "signature": signature,
        **normalized,
        "validation": validation,
    }
    deduplicated = False

    def admit(bank: list[dict[str, Any]]) -> list[dict[str, Any]]:
        nonlocal deduplicated
        deduplicated = any(item["signature"] == signature for item in bank)
        if not deduplicated:
            bank.append(template)
        sqlancer_dir = os.getenv("RECOSQL_SQLANCER_DIR")
        if sqlancer_dir:
            RunStore(Path(sqlancer_dir)).save_json("recosql-template-bank.json", bank)
        return bank

    bank = store.update_json("bank.json", admit, [])
    return {
        "template_id": template["template_id"],
        "resolved_sketch": resolved,
        "typed_bindings": bindings,
        "signature": signature,
        "source_refs": refs,
        "eligibility": True,
        "diagnostics": [],
        "validation": validation,
        "template_count": len(bank),
        "deduplicated": deduplicated,
    }


def _type_name(value: Any) -> str:
    return re.sub(r"\s+", " ", str(value).strip().lower())


def _digest(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()[:16]
