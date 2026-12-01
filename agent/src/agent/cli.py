"""Command-line entry point for RecoSQL runs."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from agent.campaign import run_cross_form_scan, run_full_campaign
from agent.config import DBMS_SPECS, DEFAULT_DBMS
from agent.runner import run_agent, run_matrix


def main() -> None:
    parser = argparse.ArgumentParser(prog="recosql", description="Run the RecoSQL SQL construction agent.")
    subparsers = parser.add_subparsers(dest="command", required=True)
    run = subparsers.add_parser("run", help="run Codex CLI with the RecoSQL MCP tools")
    mode = run.add_mutually_exclusive_group()
    mode.add_argument("--task-file", type=Path, help="Markdown prompt for a research run")
    run.add_argument(
        "--dbms", choices=sorted(DBMS_SPECS), default=DEFAULT_DBMS, help="paper-scope DBMS for a single run"
    )
    run.add_argument("--db-image", help="override the selected DBMS's pinned Docker image")
    run.add_argument("--all", action="store_true", help="run all five paper-scope DBMSs with WHERE-TLP")
    mode.add_argument(
        "--smoke", action="store_true", help="run the complete local smoke task with fixture search/read providers"
    )
    campaign = subparsers.add_parser("campaign", help="run repeated long-duration RecoSQL WHERE-TLP bug hunts")
    campaign.add_argument("--task-file", type=Path, required=True, help="task prompt for each independent Agent run")
    target = campaign.add_mutually_exclusive_group()
    target.add_argument("--dbms", choices=sorted(DBMS_SPECS), help="run one paper-scope DBMS")
    target.add_argument("--all", action="store_true", help="run all five paper-scope DBMSs")
    campaign.add_argument("--hours", type=float, default=6, help="wall-clock duration per repetition (default: 6)")
    campaign.add_argument("--repetitions", type=int, default=3, help="independent Agent/generator repetitions")
    campaign.add_argument("--seed-base", type=int, default=20261011, help="first shared seed across DBMSs")
    campaign.add_argument("--batch-size", type=int, default=1000, help="generated cases per saved SQL batch")
    scan = subparsers.add_parser("scan", help="replay every admitted generator under the cross-form oracle")
    scan.add_argument("--minutes", type=float, default=15, help="wall-clock duration per DBMS")
    scan.add_argument("--seed", type=int, default=20261012, help="first generator seed")
    scan.add_argument("--batch-size", type=int, default=1000, help="generated cases per saved SQL batch")
    scan.add_argument("--dbms", choices=sorted(DBMS_SPECS), action="append", help="restrict the scan to one DBMS")
    scan.add_argument("--output-dir", type=Path, help="parent directory for the scan (default: output/)")
    args = parser.parse_args()

    try:
        project_dir = Path(__file__).resolve().parents[2]
        if args.command == "scan":
            if args.minutes <= 0:
                parser.error("--minutes must be positive")
            output = run_cross_form_scan(
                project_dir,
                args.minutes,
                args.seed,
                args.batch_size,
                args.dbms,
                args.output_dir.resolve() if args.output_dir else None,
            )
            print(json.dumps({"scan_dir": str(output), "summary": str(output / "scan.json")}, ensure_ascii=False))
            return
        if args.command == "campaign":
            if args.hours <= 0:
                parser.error("--hours must be positive")
            output = run_full_campaign(
                project_dir,
                args.task_file.read_text(encoding="utf-8"),
                list(DBMS_SPECS) if args.all else [args.dbms or DEFAULT_DBMS],
                args.repetitions,
                int(args.hours * 3600),
                args.seed_base,
                args.batch_size,
            )
        else:
            task = args.task_file.read_text(encoding="utf-8") if args.task_file else None
            if args.all:
                if args.db_image:
                    parser.error("--db-image cannot be combined with --all")
                output = run_matrix(project_dir, task, args.smoke)
            else:
                output = run_agent(project_dir, args.smoke, args.db_image, task, args.dbms)
    except Exception as exc:
        print(f"RecoSQL failed: {exc}", file=sys.stderr)
        raise SystemExit(1) from exc

    print(json.dumps({"run_dir": str(output), "summary": str(output / "run.json")}, ensure_ascii=False))
