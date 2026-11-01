"""Execute and check every concrete SQL case emitted by the delivered generator."""

from dataclasses import asdict
from pathlib import Path
from typing import Any

from agent.docker import execute_dbms, run_tlp_tests
from agent.sql import feature_profile, generated_cases
from agent.store import RunStore


def validate_generated_sql(
    sql_path: Path,
    dbms: str,
    image: str,
    output_dir: Path,
    templates: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    store = RunStore(output_dir)
    try:
        batch, cases = generated_cases(sql_path.read_text(encoding="utf-8"), expected_count=10)
        profiles = [feature_profile(template["testing"]["base_query"]) for template in templates or []]
        for index, case in enumerate(cases):
            observed = feature_profile(case.base_query)
            if profiles and not any(required <= observed for required in profiles):
                raise ValueError(f"Generated case {index + 1} omits the admitted SQL feature operations.")
    except Exception as exc:
        store.save_json("generated-sql-tlp.json", {"passed": False, "error": str(exc), "cases": []})
        store.save_json("generated-sql-execution.json", {"error": "Skipped after SQL contract validation failed."})
        return {
            "case_count": 0,
            "partition_form_valid": False,
            "execution_passed": False,
            "generated_tlp_passed": False,
            "oracle_mismatch_cases": 0,
            "oracle_findings": [],
            "all_outcomes_observed": False,
            "error": str(exc),
        }
    execution = execute_dbms(batch, dbms, image, timeout_seconds=300)
    testing = run_tlp_tests([asdict(case) for case in cases], image, timeout_seconds=300, dbms=dbms)
    store.save_json("generated-sql-execution.json", execution)
    store.save_json("generated-sql-tlp.json", testing)
    reports = testing.get("cases", [])
    mismatches = [report for report in reports if report.get("findings")]
    if mismatches:
        store.save_json(
            "bug-candidates.json",
            {
                "oracle": "cross-form WHERE-TLP",
                "dbms": dbms,
                "image": image,
                "cases": [
                    {
                        "case": report["case"],
                        "findings": report["findings"],
                        "row_counts": report.get("row_counts", {}),
                        "branch_errors": report.get("branch_errors", {}),
                        "sql": asdict(cases[report["case"] - 1]),
                    }
                    for report in mismatches
                ],
            },
        )
    return {
        "case_count": len(cases),
        "partition_form_valid": True,
        "partition_counts": {truth: len(cases) for truth in ("TRUE", "FALSE", "UNKNOWN")},
        "execution_passed": not execution.get("error") and len(execution.get("statements", [])) == len(batch),
        "generated_tlp_passed": testing.get("passed") is True,
        "oracle_mismatch_cases": len(mismatches),
        "oracle_findings": sorted({finding for report in mismatches for finding in report["findings"]}),
        "partition_rows": [report.get("row_counts", {}) for report in reports],
        "all_outcomes_observed": len(reports) == len(cases)
        and all(
            all(report.get("row_counts", {}).get(f"istest_{truth}", 0) > 0 for truth in ("true", "false", "unknown"))
            for report in reports
        ),
        "generated_sql_execution_error": execution.get("error"),
        "generated_sql_tlp_error": testing.get("error"),
    }
