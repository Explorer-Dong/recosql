"""stdio MCP server consumed by the pinned Codex CLI agent."""

import asyncio
from pathlib import Path

from dotenv import load_dotenv
from mcp.server.fastmcp import FastMCP

from agent.tools import combine_tool, execute_tool, fold_tool, read_tool, search_tool

mcp = FastMCP("recosql-sql-agent")


@mcp.tool(
    name="search",
    description="Search DBMS documentation through Serper (or the smoke fixture). Returns up to ten source results.",
)
async def search(query: str, official_domains: list[str] | None = None, version_hint: str | None = None) -> dict:
    return await asyncio.to_thread(search_tool, query, official_domains, version_hint)


@mcp.tool(
    name="read", description="Read a rendered documentation page in portions and retain its URL and content hash."
)
async def read(url: str, offset: int = 0, max_chars: int = 24000) -> dict:
    return await read_tool(url, offset, max_chars)


@mcp.tool(
    name="execute",
    description=(
        "Run a SQL sequence on the requested supported DBMS and pinned Docker image in a fresh isolated container; "
        "return statement results, version, image digest, and timings. Use the DBMS/image supplied for this run."
    ),
)
async def execute(dbms: str, pinned_image: str, sql_sequence: list[str], timeout_seconds: int = 60) -> dict:
    return await asyncio.to_thread(execute_tool, dbms, pinned_image, sql_sequence, timeout_seconds)


@mcp.tool(
    name="fold",
    description=(
        "Install a structured episodic, working, and tool-memory checkpoint with evidence references; "
        "the agent supplies the consolidated fields and the controller then starts a fresh session from durable state."
    ),
)
async def fold(reason: str, episodic: dict, working: dict, tool: dict, evidence_refs: list[str] | None = None) -> dict:
    return await asyncio.to_thread(fold_tool, reason, episodic, working, tool, evidence_refs)


@mcp.tool(
    name="combine",
    description=(
        "Admit a TLP template only if its typed holes/contracts validate and the resolved SQL passes "
        "real DBMS/TLP execution. Required shapes: feature_contracts=[{id,input_type,output_type}], "
        "bindings maps every "
        "{{hole}} name to {expression,type,supplier}, dependency_edges=[{from,to}] using contract IDs, and oracle="
        "{kind:'TLP',boundary:'outer relation',deterministic:true,stable_snapshot:true,bag_semantics:true}. "
        "The sketch must itself be one TLP branch, e.g. `SELECT * FROM (SELECT ...) q WHERE ({{predicate}}) IS TRUE`; "
        "do not omit `IS TRUE`. testing must include base_query (the resolved SELECT before that outer WHERE), "
        "predicate (the same outer expression), and setup_sql (a list). "
        "source_refs must be exact URLs returned by read."
    ),
)
async def combine(
    feature_contracts: list[dict],
    sketch: str,
    bindings: dict[str, dict],
    dependency_edges: list[dict[str, str]],
    setup_requirements: list[str],
    oracle: dict,
    testing: dict,
    source_refs: list[str] | None = None,
) -> dict:
    return await asyncio.to_thread(
        combine_tool,
        feature_contracts,
        sketch,
        bindings,
        dependency_edges,
        setup_requirements,
        oracle,
        testing,
        source_refs,
    )


def main() -> None:
    # Load credentials only inside the MCP child process, never into Codex's shell context.
    project_dir = Path(__file__).resolve().parents[2]
    load_dotenv(project_dir / ".env", override=False)
    mcp.run(transport="stdio")
