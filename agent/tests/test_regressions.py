"""Regression coverage for admission, artifact integrity, SQL semantics, and process failures."""

from __future__ import annotations

import asyncio
import csv
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any
from unittest.mock import patch

from agent import runner, tools
from agent.campaign import (
    _branch_forms,
    _error_signature,
    discover_admitted_runs,
    run_generator_campaign,
)
from agent.config import MAX_ACTIONS
from agent.docker import SqlExecutionError, _json_bag, _psql_sequence, _row_bag, execute_postgres
from agent.engines import _crate_written_table, _dialect_sql
from agent.oracle import (
    NON_BOOLEAN_TEST_FORMS,
    PREDICATE_FORMS,
    canonical_queries,
    classify,
    predicate_forms,
)
from agent.providers import SMOKE_PAGE, SMOKE_URL, search
from agent.sessions import run_captured, run_codex
from agent.sql import GeneratedCase, generated_cases, setup_relation_names, template_test
from agent.store import RunStore
from agent.validation import validate_generated_sql


def csv_json(value: str) -> str:
    output = io.StringIO()
    csv.writer(output).writerow([value])
    return output.getvalue()


def triple(base: str = "SELECT 1 AS id", predicate: str = "id > 0") -> str:
    return (
        ";\n".join(f"SELECT * FROM ({base}) q WHERE ({predicate}) IS {truth}" for truth in ("TRUE", "FALSE", "UNKNOWN"))
        + ";"
    )


class StoreTests(unittest.TestCase):
    def test_parallel_instances_share_budget(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with ThreadPoolExecutor(max_workers=16) as pool:
                actions = list(pool.map(lambda _: RunStore(root).take_action("execute"), range(100)))
            accepted = [action for action in actions if action is not None]
            self.assertEqual(sorted(accepted), list(range(1, MAX_ACTIONS + 1)))
            self.assertEqual(RunStore(root).action_count, MAX_ACTIONS)

    def test_parallel_bank_updates_do_not_lose_templates(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with ThreadPoolExecutor(max_workers=16) as pool:
                list(
                    pool.map(
                        lambda number: RunStore(root).update_json("bank.json", lambda bank: bank + [number], []),
                        range(50),
                    )
                )
            self.assertEqual(sorted(RunStore(root).load_json("bank.json")), list(range(50)))


class ToolTests(unittest.TestCase):
    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.store = RunStore(self.root)
        self.env = patch.dict(
            os.environ,
            {
                "RECOSQL_RUN_DIR": str(self.root),
                "RECOSQL_DEMO": "1",
                "RECOSQL_DBMS": "cratedb",
                "RECOSQL_DB_IMAGE": "crate:6.4.2",
                "RECOSQL_SQLANCER_DIR": str(self.root / "sqlancer"),
            },
        )
        self.env.start()
        self.addCleanup(self.env.stop)
        self.store.save_json(
            f"sources/page-{tools._digest(SMOKE_URL)}.json",
            {"url": SMOKE_URL, "content_hash": "stub", "browser_status": "fixture"},
        )
        self.arguments: dict[str, Any] = {
            "feature_contracts": [{"id": "literal", "input_type": "integer", "output_type": "integer"}],
            "sketch": "SELECT * FROM (SELECT {{value}} AS id) q WHERE ({{predicate}}) IS TRUE",
            "bindings": {
                "value": {"expression": "1", "type": "integer", "supplier": "random integer"},
                "predicate": {"expression": "id > 0", "type": "boolean", "supplier": "comparison"},
            },
            "dependency_edges": [],
            "setup_requirements": [],
            "oracle": {
                "kind": "TLP",
                "boundary": "outer relation",
                "deterministic": True,
                "stable_snapshot": True,
                "bag_semantics": True,
            },
            "testing": {"base_query": "SELECT 1 AS id", "predicate": "id > 0", "setup_sql": []},
            "source_refs": [SMOKE_URL],
        }

    def test_bad_binding_is_rejected_and_logged(self) -> None:
        self.arguments["bindings"]["value"] = []
        result = tools.combine_tool(**self.arguments)
        self.assertFalse(result["eligibility"])
        event = json.loads((self.root / "tool-events.jsonl").read_text())
        self.assertEqual(event["arguments"]["bindings"]["value"], [])

    def test_unrelated_testing_query_cannot_admit_sketch(self) -> None:
        self.arguments["testing"]["base_query"] = "SELECT 99 AS id"
        with patch("agent.tools.run_tlp_test") as execute:
            result = tools.combine_tool(**self.arguments)
        self.assertFalse(result["eligibility"])
        execute.assert_not_called()

    def test_failed_sql_validation_is_not_admitted(self) -> None:
        with patch("agent.tools.run_tlp_test", return_value={"passed": False, "error": "invalid SQL"}):
            result = tools.combine_tool(**self.arguments)
        self.assertFalse(result["eligibility"])
        self.assertFalse((self.root / "bank.json").exists())

    def test_partition_mismatch_is_kept_as_a_bug_candidate(self) -> None:
        mismatch = {
            "passed": False,
            "error": "The DBMS partitions the relation inconsistently.",
            "findings": ["form_disagreement_true"],
            "row_counts": {"original": 3, "istest_true": 2, "canonical_true": 3},
            "branch_errors": {},
        }
        with patch("agent.tools.run_tlp_test", return_value=mismatch):
            result = tools.combine_tool(**self.arguments)
        self.assertFalse(result["eligibility"])
        self.assertTrue(result["bug_candidate"])
        candidates = self.store.load_json("candidates.json")
        self.assertEqual(len(candidates), 1)
        self.assertEqual(candidates[0]["findings"], ["form_disagreement_true"])
        self.assertEqual(candidates[0]["testing"]["predicate"], "id > 0")

    def test_duplicate_templates_are_not_appended(self) -> None:
        with patch("agent.tools.run_tlp_test", return_value={"passed": True}):
            first = tools.combine_tool(**self.arguments)
            second = tools.combine_tool(**self.arguments)
        self.assertTrue(first["eligibility"])
        self.assertTrue(second["deduplicated"])
        self.assertEqual(len(self.store.load_json("bank.json")), 1)

    def test_dependency_cycles_are_rejected(self) -> None:
        self.arguments["feature_contracts"].append({"id": "other", "input_type": "integer", "output_type": "integer"})
        self.arguments["dependency_edges"] = [{"from": "literal", "to": "other"}, {"from": "other", "to": "literal"}]
        result = tools.combine_tool(**self.arguments)
        self.assertFalse(result["eligibility"])
        self.assertTrue(any("cycle" in item for item in result["diagnostics"]))

    def test_inner_oracle_boundary_is_rejected(self) -> None:
        self.arguments["oracle"]["boundary"] = "inner relation"
        self.assertFalse(tools.combine_tool(**self.arguments)["eligibility"])

    def test_pinned_image_cannot_be_changed_by_probe(self) -> None:
        with patch("agent.tools.execute_dbms") as execute:
            result = tools.execute_tool("cratedb", "crate:latest", ["SELECT 1"])
        self.assertIn("pinned", result["error"])
        execute.assert_not_called()

    def test_denied_actions_keep_arguments_without_increasing_budget(self) -> None:
        for _ in range(MAX_ACTIONS):
            self.store.take_action("read")
        result = tools.search_tool("retained query")
        self.assertTrue(result["stop"])
        self.assertEqual(self.store.action_count, MAX_ACTIONS)
        event = json.loads((self.root / "tool-events.jsonl").read_text())
        self.assertEqual(event["arguments"]["query"], "retained query")
        self.assertIsNone(event["action"])

    def test_provider_exceptions_are_logged(self) -> None:
        with patch("agent.tools.search", side_effect=ValueError("malformed response")):
            result = tools.search_tool("query")
        self.assertIn("malformed response", result["error"])
        self.assertEqual(len((self.root / "tool-events.jsonl").read_text().splitlines()), 1)

    def test_page_portions_preserve_complete_source(self) -> None:
        (self.root / f"sources/page-{tools._digest(SMOKE_URL)}.json").unlink()
        first = asyncio.run(tools.read_tool(SMOKE_URL, 0, 100))
        with patch("agent.tools.read_page", side_effect=AssertionError("must use cached source")):
            second = asyncio.run(tools.read_tool(SMOKE_URL, 100, 100))
        source = self.root / "sources" / f"{first['content_hash']}.md"
        self.assertEqual(source.read_text(), SMOKE_PAGE)
        self.assertEqual(first["markdown_portion"] + second["markdown_portion"], SMOKE_PAGE[:200])
        self.assertEqual(first["content_hash"], second["content_hash"])


class SqlTests(unittest.TestCase):
    def test_setup_relation_names_include_created_tables(self) -> None:
        self.assertEqual(
            setup_relation_names(["CREATE TABLE doc.recosql_case_1 (id INTEGER)"]),
            ["doc.recosql_case_1"],
        )

    def test_template_admission_requires_an_explicit_tlp_partition(self) -> None:
        testing = {"base_query": "SELECT * FROM (SELECT 1 AS id) q", "predicate": "id > 0", "setup_sql": []}
        with self.assertRaisesRegex(ValueError, "one outer WHERE-TLP partition"):
            template_test(
                "SELECT * FROM (SELECT 1 AS id) q WHERE id > 0",
                testing,
            )

    def test_cratedb_and_monetdb_truth_branch_adapters(self) -> None:
        for dbms in ("cratedb", "monetdb"):
            self.assertEqual(
                _dialect_sql(dbms, "SELECT * FROM q WHERE (x > 1) IS TRUE"), "SELECT * FROM q WHERE (x > 1)"
            )
            self.assertEqual(
                _dialect_sql(dbms, "SELECT * FROM q WHERE (x > 1) IS FALSE"),
                "SELECT * FROM q WHERE NOT ((x > 1))",
            )
            self.assertEqual(
                _dialect_sql(dbms, "SELECT * FROM q WHERE (x > 1) IS UNKNOWN"),
                "SELECT * FROM q WHERE ((x > 1)) IS NULL",
            )

    def test_cratedb_write_refresh_recognizes_qualified_targets(self) -> None:
        self.assertEqual(_crate_written_table('INSERT INTO doc."Event Log" (id) VALUES (1)'), 'doc."Event Log"')
        self.assertEqual(_crate_written_table("UPDATE recosql_events SET amount=1"), "recosql_events")
        self.assertEqual(_crate_written_table("DELETE FROM recosql_events WHERE id=1"), "recosql_events")
        self.assertIsNone(_crate_written_table("SELECT * FROM recosql_events"))

    def test_tidb_restores_mysql_decimal_type_name(self) -> None:
        self.assertEqual(
            _dialect_sql("tidb", "SELECT CAST(amount AS numeric(20, 0)) FROM recosql_events"),
            "SELECT CAST(amount AS DECIMAL(20, 0)) FROM recosql_events",
        )

    def test_generator_cannot_drop_admitted_feature_operations(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sql = root / "generated.sql"
            sql.write_text(triple() * 10)
            template = {"testing": {"base_query": "SELECT SUM(id) OVER () FROM events"}}
            with patch("agent.validation.execute_dbms") as execute:
                result = validate_generated_sql(sql, "cratedb", "crate:6.4.2", root, [template])
            self.assertIn("omits", result["error"])
            execute.assert_not_called()

    def test_literals_and_comments_do_not_split_cases(self) -> None:
        batch, cases = generated_cases("-- case 999\n" + triple("SELECT 'semi;-- case 8' AS payload, 1 AS id"), 1)
        self.assertEqual(len(batch), 3)
        self.assertEqual(len(cases), 1)

    def test_case_count_is_enforced(self) -> None:
        with self.assertRaisesRegex(ValueError, "Expected 10"):
            generated_cases(triple(), 10)

    def test_partition_relations_must_match(self) -> None:
        text = triple().replace(
            "SELECT 1 AS id) q WHERE (id > 0) IS FALSE", "SELECT 2 AS id) q WHERE (id > 0) IS FALSE"
        )
        with self.assertRaisesRegex(ValueError, "same relation"):
            generated_cases(text)

    def test_predicate_literal_case_is_preserved(self) -> None:
        text = triple("SELECT 'A' AS id", "id = 'A'").replace("id = 'A') IS FALSE", "id = 'a') IS FALSE")
        with self.assertRaisesRegex(ValueError, "same relation"):
            generated_cases(text)

    def test_mutation_between_partitions_is_rejected(self) -> None:
        text = triple().replace("IS TRUE;", "IS TRUE; CREATE TABLE injected(id int);")
        with self.assertRaisesRegex(ValueError, "state changes"):
            generated_cases(text)

    def test_window_inside_partition_selection_is_rejected(self) -> None:
        text = "SELECT SUM(id) OVER () FROM (SELECT 1 AS id) q WHERE (id > 0) IS TRUE"
        with self.assertRaisesRegex(ValueError, "project relation columns"):
            generated_cases(text)

    def test_tlp_decimal_bags_preserve_precision(self) -> None:
        left = _json_bag(csv_json('{"x":9007199254740992.0}'))
        right = _json_bag(csv_json('{"x":9007199254740993.0}'))
        self.assertNotEqual(left, right)
        self.assertEqual(_json_bag(csv_json('{"x":1}')), _json_bag(csv_json('{"x":1.000}')))
        self.assertNotEqual(
            _json_bag(csv_json('{"x":123456789012345678901234567890.1}')),
            _json_bag(csv_json('{"x":123456789012345678901234567890.2}')),
        )

    def test_duplicate_columns_and_numeric_strings_remain_distinct(self) -> None:
        self.assertNotEqual(_json_bag(csv_json('{"x":1,"x":2}')), _json_bag(csv_json('{"x":9,"x":2}')))
        self.assertNotEqual(_json_bag(csv_json('{"x":"1"}')), _json_bag(csv_json('{"x":1}')))

    def test_partial_probe_results_survive_later_error(self) -> None:
        with (
            patch("agent.docker._start_postgres", return_value={}),
            patch("agent.docker._cleanup", return_value={"cleanup_status": "removed"}),
            patch("agent.docker._psql_sequence", side_effect=SqlExecutionError("undefined column", ["1\n"])),
        ):
            result = execute_postgres(["SELECT 1", "SELECT missing"], "postgres:16.13")
        self.assertEqual(result["statements"][0]["rows"], [["1"]])
        self.assertIn("undefined column", result["statements"][1]["error"])

    def test_completed_results_survive_sequence_timeout(self) -> None:
        def timeout(_command, **kwargs):
            markers = [
                line.removeprefix("\\echo ") for line in kwargs["input"].splitlines() if line.startswith("\\echo ")
            ]
            captured = f"{markers[0]}\n1\n{markers[1]}\n".encode()
            raise subprocess.TimeoutExpired("docker", 1, output=captured)

        with patch("agent.docker.subprocess.run", side_effect=timeout), self.assertRaises(SqlExecutionError) as raised:
            _psql_sequence("container", ["SELECT 1", "SELECT pg_sleep(2)"], 1)
        self.assertEqual(raised.exception.outputs, ["1\n"])
        self.assertIn("timeout", str(raised.exception))

    def test_missing_docker_error_is_not_masked_by_cleanup(self) -> None:
        with patch("agent.docker.subprocess.run", side_effect=FileNotFoundError("missing Docker")):
            result = execute_postgres(["SELECT 1"], "postgres:16.13")
        self.assertIn("missing Docker", result["error"])
        self.assertEqual(result["cleanup_status"], "failed")


class OracleTests(unittest.TestCase):
    def test_canonical_form_is_the_sqlancer_partitioning(self) -> None:
        queries = canonical_queries("SELECT id FROM t", "id > 0")
        self.assertEqual(
            queries,
            {
                "true": "SELECT * FROM (SELECT id FROM t) AS _recosql_rows WHERE (id > 0)",
                "false": "SELECT * FROM (SELECT id FROM t) AS _recosql_rows WHERE NOT (id > 0)",
                "unknown": "SELECT * FROM (SELECT id FROM t) AS _recosql_rows WHERE (id > 0) IS NULL",
            },
        )

    def test_partition_forms_disagreeing_is_a_finding(self) -> None:
        original = _row_bag([[1], [2]])
        bags = {
            "istest": {
                "true": _row_bag([[1]]),
                "false": _row_bag([[2]]),
                "unknown": _row_bag([]),
            },
            "canonical": {
                "true": _row_bag([[1], [2]]),
                "false": _row_bag([]),
                "unknown": _row_bag([]),
            },
        }
        verdict = classify(original, bags, {})
        self.assertEqual(verdict["outcome"], "violation")
        self.assertEqual(verdict["findings"], ["form_disagreement_true", "form_disagreement_false"])

    def test_unsupported_branch_is_reported_separately(self) -> None:
        bags = {"istest": {"false": _row_bag([[1]]), "unknown": _row_bag([])}, "canonical": {}}
        verdict = classify(_row_bag([[1]]), bags, {"istest_true": "IS TRUE is not supported"})
        self.assertEqual(verdict["outcome"], "inconclusive")
        self.assertEqual(verdict["unsupported_branches"], ["istest_true"])
        self.assertEqual(verdict["checks_applied"], [])
        self.assertFalse(verdict["oracle_completed"])

    def test_dialect_adapter_keeps_the_istest_branch_when_requested(self) -> None:
        sql = "SELECT * FROM t WHERE (a AND b) IS UNKNOWN"
        self.assertEqual(_dialect_sql("monetdb", sql, translate_branches=False), sql)
        self.assertIn("IS NULL", _dialect_sql("monetdb", sql))

    def test_error_signature_ignores_varying_numbers(self) -> None:
        first = _error_signature("remote wall time 1783293 is too far ahead 42ms")
        second = _error_signature("remote wall time 1783299 is too far ahead 91ms")
        self.assertEqual(first, second)

    def test_error_signature_ignores_generated_relation_names(self) -> None:
        first = _error_signature(
            "Failed to remove generated test tables: recosql_sc29hz_c544: InternalError: job 1218006089370351"
        )
        second = _error_signature(
            "Failed to remove generated test tables: recosql_sc29i0_c664: InternalError: job 1218006744747243"
        )
        self.assertEqual(first, second)
        self.assertIn("recosql_RELATION", first)

    def test_predicate_forms_avoid_boolean_test_on_dialects_that_lack_it(self) -> None:
        canonical_only = {"canonical_true", "canonical_false", "canonical_unknown"}
        self.assertEqual(predicate_forms(canonical_only), NON_BOOLEAN_TEST_FORMS)
        self.assertNotIn("is_true", predicate_forms(canonical_only))
        self.assertEqual(predicate_forms({"istest_true"}), PREDICATE_FORMS)
        self.assertEqual(predicate_forms(None), PREDICATE_FORMS)

    def test_both_partition_forms_use_the_rotated_predicate(self) -> None:
        case = GeneratedCase(
            setup_sql=[],
            base_query="SELECT * FROM t",
            predicate="(flag) AND TRUE",
            partition_queries={"true": "STALE", "false": "STALE", "unknown": "STALE"},
        )
        branches = _branch_forms(case)
        self.assertNotIn("STALE", branches["istest"].values())
        self.assertEqual(
            branches["istest"]["true"],
            "SELECT * FROM (SELECT * FROM t) AS _recosql_rows WHERE ((flag) AND TRUE) IS TRUE",
        )
        self.assertEqual(
            branches["canonical"]["false"],
            "SELECT * FROM (SELECT * FROM t) AS _recosql_rows WHERE NOT ((flag) AND TRUE)",
        )


class AdmittedRunTests(unittest.TestCase):
    """`discover_admitted_runs` decides which templates a campaign may rotate across."""

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.output = Path(self.tmp.name) / "output"

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _run(
        self,
        name: str,
        dbms: str,
        created_at: str,
        generator: str,
        *,
        status: str = "passed",
        jar: bool = True,
    ) -> Path:
        agent_run = self.output / name
        workspace = agent_run / "sqlancer-plus-plus"
        source = workspace / "src/sqlancer/general/recosql/RecoSqlGenerator.java"
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text(generator, encoding="utf-8")
        if jar:
            jar_path = workspace / "target/sqlancer-2.0.0.jar"
            jar_path.parent.mkdir(parents=True, exist_ok=True)
            jar_path.write_bytes(b"pk")
        RunStore(agent_run).save_json("run.json", {"dbms": dbms, "created_at": created_at, "status": status})
        return agent_run

    def test_every_distinct_generator_is_returned_newest_first(self) -> None:
        newest = self._run("20261011T130259Z-new", "cratedb", "2026-10-11T13:02:59Z", "class A {}")
        older = self._run("20261011T041627Z-old", "cratedb", "2026-10-11T04:16:27Z", "class B {}")
        admitted = discover_admitted_runs(self.output)
        self.assertEqual(admitted["cratedb"], [newest, older])

    def test_duplicate_generators_and_unusable_runs_are_dropped(self) -> None:
        self._run("20261011T130259Z-kept", "cratedb", "2026-10-11T13:02:59Z", "class A {}")
        newest_copy = self._run("20261011T140000Z-copy", "cratedb", "2026-10-11T14:00:00Z", "class A {}")
        self._run("20261011T150000Z-nojar", "cratedb", "2026-10-11T15:00:00Z", "class C {}", jar=False)
        self._run("20261011T160000Z-failed", "cratedb", "2026-10-11T16:00:00Z", "class D {}", status="failed")
        self._run("20261011T170000Z-unknown", "sqlserver", "2026-10-11T17:00:00Z", "class E {}")
        self._run("20261011T180000Z-tidb", "tidb", "2026-10-11T18:00:00Z", "class T {}")
        admitted = discover_admitted_runs(self.output)
        self.assertEqual(admitted["cratedb"], [newest_copy])
        self.assertEqual([path.name for path in admitted["tidb"]], ["20261011T180000Z-tidb"])

    def test_campaign_requires_all_generators_to_belong_to_one_dbms(self) -> None:
        crate = self._run("20261011T130259Z-a", "cratedb", "2026-10-11T13:02:59Z", "class A {}")
        duck = self._run("20261011T140000Z-b", "duckdb", "2026-10-11T14:00:00Z", "class B {}")
        with self.assertRaisesRegex(ValueError, "one DBMS"):
            run_generator_campaign([crate, duck], 60, 1)
        with self.assertRaisesRegex(ValueError, "at least one"):
            run_generator_campaign([], 60, 1)


class ProviderTests(unittest.TestCase):
    def test_multiple_domains_use_or_and_filter_results(self) -> None:
        response = {
            "organic": [
                {"title": "a", "link": "https://postgresql.org/docs"},
                {"title": "b", "link": "https://docs.example.test/page"},
                {"title": "c", "link": "https://evilpostgresql.org/page"},
            ]
        }
        with (
            patch.dict(os.environ, {"SERPER_API_KEY": "unit-test-value"}),
            patch("agent.providers.urlopen", return_value=io.BytesIO(json.dumps(response).encode())) as request,
        ):
            result = search("window", ["postgresql.org", "docs.example.test"], None, False)
        self.assertEqual(len(result["items"]), 2)
        self.assertIn(" OR ", json.loads(request.call_args.args[0].data)["q"])


class RunnerTests(unittest.TestCase):
    def test_source_metadata_retains_first_dirty_filename(self) -> None:
        responses = [
            subprocess.CompletedProcess([], 0, " M .gitignore\n M docs/ShQveL.md\n", ""),
            subprocess.CompletedProcess([], 0, "revision\n", ""),
            subprocess.CompletedProcess([], 0, "branch\n", ""),
        ]
        with patch("agent.runner.subprocess.run", side_effect=responses):
            metadata = runner._source_metadata(Path("source"))
        self.assertEqual(metadata["source_worktree_changes"], [".gitignore", "docs/ShQveL.md"])
        self.assertEqual(metadata["git_head"], "revision")

    def test_preflight_failure_is_saved_before_codex_starts(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory) / "agent"
            project.mkdir()
            with (
                patch("agent.runner._check_runtime", side_effect=RuntimeError("Docker unavailable")),
                patch("agent.runner.run_codex") as codex,
                self.assertRaises(RuntimeError),
            ):
                runner.run_agent(project, True)
            output = next((project / "output").iterdir())
            self.assertFalse(json.loads((output / "preflight.json").read_text())["ready"])
            self.assertEqual(json.loads((output / "run.json").read_text())["status"], "failed")
            codex.assert_not_called()

    def test_failed_and_denied_tools_do_not_satisfy_smoke_usage(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "tools.jsonl"
            events = [
                {"tool": "search", "action": None, "result": {"error": "budget exhausted"}},
                {"tool": "read", "action": 1, "result": {"error": "unavailable"}},
                {"tool": "fold", "action": 2, "result": {"accepted": False}},
                {"tool": "combine", "action": 3, "result": {"eligibility": False}},
                {"tool": "execute", "action": 4, "result": {"error": None}},
            ]
            path.write_text("\n".join(json.dumps(event) for event in events))
            self.assertEqual(runner._tool_names(path, successful_only=True), {"execute"})
            self.assertEqual(len(runner._tool_names(path)), 5)

    def test_timeout_finalizes_summary_messages_and_snapshot(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            project = root / "agent"
            project.mkdir()
            source = root / "sqlancer-plus-plus"
            source.mkdir()
            (source / "baseline.java").write_text("original")
            (source / ".env").write_text("IGNORED=local-value")
            (source / "target").mkdir()
            (source / "target" / "stale.class").write_text("old build")
            (source / "external-link").symlink_to(root / "agent")

            def fail(_command, _environment, _workspace, _task, output):
                (output / "react-events.jsonl").write_text(
                    json.dumps({"type": "item.completed", "item": {"type": "agent_message", "text": "saved"}}) + "\n"
                )
                raise TimeoutError("forced timeout")

            with (
                patch("agent.runner._check_runtime", return_value={"ready": True}),
                patch("agent.runner._codex_version", return_value="0.161.0"),
                patch("agent.runner.run_codex", side_effect=fail),
                self.assertRaises(RuntimeError),
            ):
                runner.run_agent(project, True)
            output = next((project / "output").iterdir())
            self.assertEqual(json.loads((output / "run.json").read_text())["status"], "failed")
            self.assertIn("saved", (output / "react-messages.jsonl").read_text())
            self.assertTrue((output / "sqlancer-changes.json").exists())
            self.assertEqual((source / "baseline.java").read_text(), "original")
            workspace = output / "sqlancer-plus-plus"
            self.assertFalse((workspace / ".env").exists())
            self.assertFalse((workspace / "target").exists())
            self.assertFalse((workspace / "external-link").exists())

    def test_failed_generator_build_still_archives_source(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            workspace, output = root / "workspace", root / "output"
            output.mkdir()
            source = workspace / runner.GENERATOR_SOURCE
            source.parent.mkdir(parents=True)
            source.write_text("broken source retained")
            with patch(
                "agent.runner.run_captured", return_value=subprocess.CompletedProcess(["mvn"], 1, "", "failure")
            ):
                result = runner._build_and_run_generator(workspace, output, "cratedb", "crate:6.4.2")
            self.assertFalse(result["built"])
            self.assertEqual((output / "sql-generator" / runner.GENERATOR_SOURCE).read_text(), source.read_text())

    def test_fold_starts_fresh_session_from_durable_state(self) -> None:
        script = """import json, os, sys, time
from pathlib import Path
root = Path(os.environ['RECOSQL_RUN_DIR'])
prompt = sys.stdin.read()
if not (root / 'checkpoint.json').exists():
    (root / 'checkpoint.json').write_text(json.dumps({'action': 1, 'working': {'next': 'finish'}}))
    (root / 'action-count.txt').write_text('1')
    event = {'type':'item.completed', 'item':{'type':'mcp_tool_call','server':'recosql','tool':'fold'}}
    print(json.dumps(event), flush=True)
    time.sleep(60)
else:
    assert 'CONTROLLER RESUME' in prompt and 'finish' in prompt
    print(json.dumps({'type':'item.completed','item':{'type':'agent_message','text':'resumed'}}), flush=True)
"""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            executable = root / "fake_cli.py"
            executable.write_text(script)
            result = run_codex(
                [sys.executable, str(executable)],
                {**os.environ, "RECOSQL_RUN_DIR": str(root)},
                root,
                "task",
                root,
                timeout=5,
            )
            self.assertEqual(result.returncode, 0)
            sessions = json.loads((root / "react-sessions.json").read_text())
            self.assertEqual([session["status"] for session in sessions], ["folded", "completed"])
            events = [json.loads(line) for line in (root / "react-events.jsonl").read_text().splitlines()]
            self.assertEqual(sum(event["type"] == "recosql.user_message" for event in events), 2)

    def test_build_timeout_terminates_child_process(self) -> None:
        script = (
            "import subprocess,sys,time;from pathlib import Path;"
            "child=subprocess.Popen([sys.executable,'-c','import time;time.sleep(60)']);"
            "Path('child.pid').write_text(str(child.pid));time.sleep(60)"
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(subprocess.TimeoutExpired):
                run_captured([sys.executable, "-c", script], root, timeout=1)
            child = (root / "child.pid").read_text()
            stat = Path(f"/proc/{child}/stat")
            if stat.exists():
                self.assertEqual(stat.read_text().split()[2], "Z")


if __name__ == "__main__":
    unittest.main()
