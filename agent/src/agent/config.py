"""Runtime settings shared by the runner and MCP tool server."""

from __future__ import annotations

import os
from pathlib import Path
from typing import NamedTuple

CODEX_PACKAGE = "@openai/codex@0.161.0"
CODEX_MODEL = "gpt-6-luna"
CODEX_REASONING_EFFORT = "xhigh"
MAX_ACTIONS = 32
DEFAULT_DBMS = "cratedb"


class DbmsSpec(NamedTuple):
    name: str
    image: str
    engine: str


DBMS_SPECS = {
    "cratedb": DbmsSpec("cratedb", "crate:6.4.2", "CRATE"),
    "cockroachdb": DbmsSpec("cockroachdb", "cockroachdb/cockroach:v25.4.14", "COCKROACHDB"),
    "duckdb": DbmsSpec("duckdb", "duckdb/duckdb:1.5.6", "DUCKDB"),
    "monetdb": DbmsSpec("monetdb", "monetdb/monetdb:Dec2025-SP3", "MONETDB"),
    "tidb": DbmsSpec("tidb", "pingcap/tidb:v8.5.8", "TIDB"),
}
EXTRA_DBMS = {"mysql", "mariadb"}
DBMS_ALIASES = {"crate": "cratedb", "cockroach": "cockroachdb"}


def env_bool(name: str, default: bool = False) -> bool:
    value = os.getenv(name)
    return default if value is None else value.lower() in {"1", "true", "yes", "on"}


def run_dir() -> Path:
    path = Path(os.getenv("RECOSQL_RUN_DIR", "output/latest")).expanduser().resolve()
    path.mkdir(parents=True, exist_ok=True)
    return path


def normalize_dbms(value: str | None = None) -> str:
    name = (value or os.getenv("RECOSQL_DBMS", DEFAULT_DBMS)).strip().lower()
    name = DBMS_ALIASES.get(name, name)
    if name not in DBMS_SPECS and name not in EXTRA_DBMS:
        supported = ", ".join((*DBMS_SPECS, *sorted(EXTRA_DBMS)))
        raise ValueError(f"Unsupported DBMS {name!r}; choose from {supported}.")
    return name


def db_image(dbms: str | None = None) -> str:
    name = normalize_dbms(dbms)
    return os.getenv("RECOSQL_DB_IMAGE", DBMS_SPECS[name].image)
