"""Cross-form WHERE-TLP oracle.

SQLancer's canonical partitions (`p`, `NOT p`, `p IS NULL`) and the IS-test
partitions (`p IS TRUE`, `p IS FALSE`, `p IS UNKNOWN`) are semantically
equivalent in a correct DBMS, but a DBMS optimizer treats them differently:
bare predicates are pushed into index scans and rewrite rules, BooleanTest
nodes usually are not. Running both forms over the same relation and predicate
turns that path difference into an oracle instead of an assumption.
"""

from __future__ import annotations

from collections import Counter
from typing import Any

TRUTHS = ("true", "false", "unknown")
FORMS = ("istest", "canonical")
PROBE_RELATION = "SELECT 1 AS id, TRUE AS flag"
PROBE_PREDICATE = "flag AND id > 0"

# Predicate rewrites that keep the partition sound for any predicate, but route it through different
# optimizer nodes: constant-folded conjunctions/disjunctions, double negation, a nested BooleanTest,
# or a CASE search argument.
PREDICATE_FORMS = (
    "bare",
    "double_negation",
    "and_true",
    "or_false",
    "is_true",
    "is_not_false",
    "and_not_null",
    "case_when",
)
NON_BOOLEAN_TEST_FORMS = ("bare", "double_negation", "and_true", "or_false")


def predicate_forms(accepted: set[str] | None) -> tuple[str, ...]:
    """Return the predicate rewrites this engine can actually parse."""
    if accepted is not None and "istest_true" not in accepted:
        return NON_BOOLEAN_TEST_FORMS
    return PREDICATE_FORMS


def expand_predicate(predicate: str, form: str) -> str:
    """Rewrite a predicate into an equivalent partitioning expression."""
    guarded = f"({predicate})"
    return {
        "bare": guarded,
        "double_negation": f"NOT (NOT {guarded})",
        "and_true": f"{guarded} AND TRUE",
        "or_false": f"{guarded} OR FALSE",
        "is_true": f"{guarded} IS TRUE",
        "is_not_false": f"NOT ({guarded} IS FALSE)",
        "and_not_null": f"{guarded} AND ({guarded} IS NOT NULL)",
        "case_when": f"CASE WHEN {guarded} THEN TRUE ELSE FALSE END",
    }[form]


def branch_queries(base_query: str, predicate: str) -> dict[str, str]:
    """Return all six partition branches keyed as `<form>_<truth>`."""
    branches: dict[str, str] = {}
    for truth, sql in canonical_queries(base_query, predicate).items():
        branches[f"canonical_{truth}"] = sql
    for truth in TRUTHS:
        branches[f"istest_{truth}"] = istest_query(base_query, predicate, truth)
    return branches


def istest_query(base_query: str, predicate: str, truth: str) -> str:
    return f"SELECT * FROM ({base_query}) AS _recosql_rows WHERE ({predicate}) IS {truth.upper()}"


def probe_forms(execute: Any) -> tuple[set[str], dict[str, str]]:
    """Ask the engine which partition branches it accepts, using one literal relation.

    MonetDB rejects every BooleanTest and CrateDB rejects `IS UNKNOWN`, so a campaign that
    discovers this once avoids three guaranteed failed round-trips per generated case.
    """
    accepted: set[str] = set()
    errors: dict[str, str] = {}
    for name, sql in branch_queries(PROBE_RELATION, PROBE_PREDICATE).items():
        try:
            execute(sql)
        except Exception as exc:
            errors[name] = f"{type(exc).__name__}: {exc}"[:300]
        else:
            accepted.add(name)
    return accepted, errors


def canonical_queries(base_query: str, predicate: str) -> dict[str, str]:
    """Return SQLancer's canonical partition form for the same outer relation."""
    relation = f"({base_query}) AS _recosql_rows"
    guarded = f"({predicate})"
    return {
        "true": f"SELECT * FROM {relation} WHERE {guarded}",
        "false": f"SELECT * FROM {relation} WHERE NOT {guarded}",
        "unknown": f"SELECT * FROM {relation} WHERE {guarded} IS NULL",
    }


def classify(
    original: Counter[str],
    bags: dict[str, dict[str, Counter[str]]],
    branch_errors: dict[str, str],
) -> dict[str, Any]:
    """Compare the original bag with each partition form and with the other form."""
    reference = original
    findings: list[str] = []
    checks: list[str] = []
    counts: dict[str, int] = {"original": sum(reference.values())}
    stored: dict[str, dict[str, int]] = {}
    for form, truth in [(form, truth) for form in FORMS for truth in TRUTHS]:
        key = f"{form}_{truth}"
        bag = bags.get(form, {}).get(truth)
        if bag is None:
            continue
        counts[key] = sum(bag.values())
        stored[key] = dict(bag)
    for form in FORMS:
        available = [bags.get(form, {}).get(truth) for truth in TRUTHS]
        if any(bag is None for bag in available):
            continue
        checks.append(f"{form}_union")
        union: Counter[str] = Counter()
        for bag in available:
            union.update(bag)
        if union != reference:
            findings.append(f"{form}_union_mismatch")
    for truth in TRUTHS:
        first = bags.get("istest", {}).get(truth)
        second = bags.get("canonical", {}).get(truth)
        if first is None or second is None:
            continue
        checks.append(f"form_equivalence_{truth}")
        if first != second:
            findings.append(f"form_disagreement_{truth}")
    return {
        "outcome": "violation" if findings else "passed" if checks else "inconclusive",
        "oracle_completed": bool(checks),
        "partition_union_completed": any(check.endswith("_union") for check in checks),
        "findings": findings,
        "checks_applied": checks,
        "row_counts": counts,
        "result_bags": stored,
        "branch_errors": branch_errors,
        "unsupported_branches": sorted(branch_errors),
    }
