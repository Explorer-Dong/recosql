"""PostgreSQL parsing and the outer-relation TLP interface.

Use the PostgreSQL 16 parser rather than splitting on semicolons or SQL comments.
This keeps literals, quoted identifiers, and CTEs intact.
"""

from __future__ import annotations

from copy import deepcopy
from dataclasses import dataclass, field
from typing import Any

from pglast import ast, parse_sql
from pglast.stream import RawStream


def statements(sql: str) -> list[str]:
    return [RawStream()(raw.stmt) for raw in parse_sql(sql)]


def setup_statements(sql: str) -> list[str]:
    parsed = parse_sql(sql)
    if any(isinstance(raw.stmt, ast.TransactionStmt) for raw in parsed):
        raise ValueError("Setup cannot override the oracle's transaction and snapshot boundary.")
    return [RawStream()(raw.stmt) for raw in parsed]


def setup_relation_names(sql_statements: list[str]) -> list[str]:
    """Return created table names from setup SQL for campaign namespace checks."""
    return [".".join(parts) for parts in setup_relation_parts(sql_statements)]


def setup_relation_parts(sql_statements: list[str]) -> list[list[str]]:
    """Return created table identifiers as schema/table components."""
    names: list[list[str]] = []
    for sql in sql_statements:
        for raw in parse_sql(sql):
            if isinstance(raw.stmt, ast.CreateStmt):
                relation = raw.stmt.relation
                names.append([part for part in (relation.schemaname, relation.relname) if part])
    return names


def select(sql: str) -> Any:
    parsed = parse_sql(sql)
    if len(parsed) != 1 or not isinstance(parsed[0].stmt, ast.SelectStmt):
        raise ValueError("Expected exactly one SELECT query.")
    return parsed[0].stmt


def expression(sql: str) -> str:
    query = select(f"SELECT 1 WHERE ({sql})")
    return RawStream()(query.whereClause)


def feature_profile(sql: str) -> set[str]:
    """Track operations and the columns that bind them into an interaction.

    A flat feature set cannot distinguish ``x > 0`` from ``y > 0`` when both
    queries contain the same comparison operator.  The column-bearing entries
    below preserve that relationship while still ignoring sampled literals.
    """
    features: set[str] = set()

    def column_names(value: Any) -> set[str]:
        names: set[str] = set()
        if isinstance(value, dict):
            if value.get("@") == "ColumnRef":
                parts = [part.get("sval") for part in value.get("fields") or () if isinstance(part, dict)]
                if parts and all(isinstance(part, str) for part in parts):
                    names.add(".".join(parts))
            for child in value.values():
                names.update(column_names(child))
        elif isinstance(value, (list, tuple)):
            for child in value:
                names.update(column_names(child))
        return names

    def operation_name(value: dict[str, Any]) -> str | None:
        kind = value.get("@")
        names = (
            value.get("funcname")
            if kind == "FuncCall"
            else value.get("typeName", {}).get("names")
            if kind == "TypeCast"
            else value.get("name")
            if kind == "A_Expr"
            else None
        )
        if kind not in {"FuncCall", "TypeCast", "A_Expr"} or not names:
            return None
        return f"{kind}:" + ".".join(part["sval"] for part in names)

    def walk(value: Any) -> None:
        if isinstance(value, dict):
            kind = value.get("@")
            operation = operation_name(value)
            if operation:
                features.add(operation)
                columns = sorted(column_names(value))
                if columns:
                    features.add(f"{operation}|columns=" + ",".join(columns))
            elif kind == "WindowDef":
                features.add("window")
                columns = sorted(column_names(value))
                if columns:
                    features.add("window|columns=" + ",".join(columns))
            elif kind == "JoinExpr":
                features.add("join:" + value["jointype"]["name"])
                columns = sorted(column_names(value))
                if columns:
                    features.add("join|columns=" + ",".join(columns))
            for child in value.values():
                walk(child)
        elif isinstance(value, (list, tuple)):
            for child in value:
                walk(child)

    walk(select(sql)())
    return features


def partition(query: Any) -> dict[str, str] | None:
    """Extract a partition and enforce that its WHERE filters an already computed relation."""
    if not isinstance(query, ast.SelectStmt) or not isinstance(query.whereClause, ast.BooleanTest):
        return None
    truth = query.whereClause.booltesttype.name.removeprefix("IS_")
    if truth not in {"TRUE", "FALSE", "UNKNOWN"}:
        return None
    if len(query.fromClause or ()) != 1 or not isinstance(query.fromClause[0], ast.RangeSubselect):
        raise ValueError("TLP partitions must select from a subquery at the outer relation boundary.")
    if (
        any(
            getattr(query, name, None)
            for name in (
                "groupClause",
                "havingClause",
                "windowClause",
                "distinctClause",
                "limitCount",
                "limitOffset",
                "intoClause",
                "lockingClause",
            )
        )
        or query.op.name != "SETOP_NONE"
    ):
        raise ValueError("The outer TLP selection must not aggregate, deduplicate, limit, or combine results.")
    if any(not isinstance(target.val, ast.ColumnRef) for target in query.targetList or ()):
        raise ValueError("The outer TLP selection must project relation columns or '*'.")
    if query.withClause and any(not isinstance(cte.ctequery, ast.SelectStmt) for cte in query.withClause.ctes):
        raise ValueError("TLP queries cannot contain data-modifying CTEs.")
    base = deepcopy(query)
    base.whereClause = None
    return {
        "query": RawStream()(query),
        "base_query": RawStream()(base),
        "inner_query": RawStream()(query.fromClause[0].subquery),
        "predicate": RawStream()(query.whereClause.arg),
        "truth": truth.lower(),
    }


def template_test(resolved: str, testing: dict[str, Any]) -> dict[str, Any]:
    """Bind admission to the resolved sketch, rejecting unrelated declared testing queries."""
    query = select(resolved)
    declared_base = RawStream()(select(str(testing.get("base_query", ""))))
    predicate = expression(str(testing.get("predicate", "")))
    branch = partition(query)
    if not branch:
        raise ValueError("Resolved sketch must be one outer WHERE-TLP partition, e.g. WHERE (predicate) IS TRUE.")
    if declared_base not in {branch["base_query"], branch["inner_query"]}:
        raise ValueError("testing.base_query does not describe the resolved sketch's relation.")
    if predicate != branch["predicate"]:
        raise ValueError("testing.predicate differs from the resolved sketch's predicate.")
    base = branch["base_query"]
    setup = [item for sql in testing.get("setup_sql", []) for item in setup_statements(sql)]
    return {**testing, "base_query": base, "predicate": predicate, "setup_sql": setup}


@dataclass
class GeneratedCase:
    setup_sql: list[str]
    base_query: str
    predicate: str
    partition_queries: dict[str, str] = field(default_factory=dict)


def generated_cases(sql: str, expected_count: int | None = None) -> tuple[list[str], list[GeneratedCase]]:
    """Group consecutive partition triples by SQL structure; comments have no protocol role."""
    queries = [raw.stmt for raw in parse_sql(sql)]
    batch = [RawStream()(query) for query in queries]
    cases: list[GeneratedCase] = []
    setup: list[str] = []
    branches: list[dict[str, str]] = []
    for query, text in zip(queries, batch, strict=True):
        if not isinstance(query, ast.SelectStmt):
            if isinstance(query, ast.TransactionStmt):
                raise ValueError("Generated setup cannot override the oracle's transaction boundary.")
            if branches:
                raise ValueError("Database state changes between partitions of the same case.")
            setup.append(text)
            continue
        branch = partition(query)
        if not branch:
            raise ValueError("Each emitted SELECT must be an outer-relation IS TRUE/FALSE/UNKNOWN partition.")
        branches.append(branch)
        if len(branches) == 3:
            if {item["truth"] for item in branches} != {"true", "false", "unknown"}:
                raise ValueError("Each case must contain exactly one TRUE, FALSE, and UNKNOWN partition.")
            if (
                len({item["base_query"] for item in branches}) != 1
                or len({item["predicate"] for item in branches}) != 1
            ):
                raise ValueError("Partition queries must use the same relation, projection, and predicate.")
            cases.append(
                GeneratedCase(
                    setup,
                    branch["base_query"],
                    branch["predicate"],
                    {item["truth"]: item["query"] for item in branches},
                )
            )
            setup, branches = [], []
    if branches or not cases:
        raise ValueError("Generated SQL contains an incomplete or empty TLP case sequence.")
    if expected_count is not None and len(cases) != expected_count:
        raise ValueError(f"Expected {expected_count} generated cases, received {len(cases)}.")
    return batch, cases
