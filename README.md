# RecoSQL

From Features to Interactions: Detecting Database Logic Bugs with an Autonomous Agent Based on Relational Complexity Reduction.

## Run

Requires Docker, `uv`, Node.js (`npx`), Java 11+, Maven, `git`, and Codex CLI login.

```sh
cd agent
uv sync
cp .env.example .env  # set SERPER_API_KEY and CRAWL4AI_TOKEN (not needed for --smoke)
npx --yes @openai/codex@0.161.0 login
docker compose -f docker-compose.crawl4ai.yml up -d

# Smoke test (local fixtures)
uv run recosql run --smoke --dbms duckdb

# Full run or multi-hour campaign (--dbms: cratedb|cockroachdb|duckdb|monetdb|tidb, or --all)
uv run recosql run --dbms cratedb --task-file <task.md>
uv run recosql campaign --all --task-file <task.md> --hours 6 --repetitions 3
```

Artifacts and logs are saved under `agent/output/<run-id>/`. To replay an individual bug, run the self-contained Docker snippet in its linked `REPORT.md`.

## Bug list

| DBMS | Report | Status | Replay | Latest reproducible version |
| :---: | :---: | :---- | :---: | :---- |
| CrateDB | [issue#20105](https://github.com/crate/crate/issues/20105) | Bug; fixed in `6.4.4` and up | [REPORT.md](bugs/cratedb/20260829-boolean-pk-default-true/REPORT.md) | `6.4.3` |
| CrateDB | [issue#20106](https://github.com/crate/crate/issues/20106) | Bug; fixed in `6.4.4` and up | [REPORT.md](bugs/cratedb/20260829-boolean-pk-default-true/REPORT.md) | `6.4.3` |
| CrateDB | [issue#20107](https://github.com/crate/crate/issues/20107) | Bug; fixed in `6.4.6` and up | [REPORT.md](bugs/cratedb/20260831-orderby-infinity-null/REPORT.md) | `6.4.5` |
| CrateDB | [issue#20308](https://github.com/crate/crate/issues/20308) | Bug; fixed in `6.4.6` and up | [REPORT.md](bugs/cratedb/20260930-geo-distance-null-filter/REPORT.md) | `6.4.5` |
| CrateDB | [issue#20309](https://github.com/crate/crate/issues/20309) | Bug; fixed in `6.4.6` and up | [REPORT.md](bugs/cratedb/20260930-geo-distance-null-predicate-error/REPORT.md) | `6.4.5` |
| CrateDB | [issue#20310](https://github.com/crate/crate/issues/20310) | Bug; fixed in `6.4.6` and up | [REPORT.md](bugs/cratedb/20260930-geo-distance-null-range-filter/REPORT.md) | `6.4.5` |
| CrateDB | [issue#20336](https://github.com/crate/crate/issues/20336) | Bug; fixed in `6.4.6` and up | [REPORT.md](bugs/cratedb/20261007-nan-range-filter-drops-rows/REPORT.md) | `6.4.5` |
| CrateDB | [issue#20363](https://github.com/crate/crate/issues/20363) | Not a bug | [REPORT.md](bugs/cratedb/20261007-multirow-insert-silent-drop/REPORT.md) | - |
| DuckDB | Unreported | Bug, duplicate of [issue#23933](https://github.com/duckdb/duckdb/issues/23933); fixed in `2.0.0` and up | [REPORT.md](bugs/duckdb/20260928-asof-null-order-key-pr24199/REPORT.md) | `1.5.6` |
| DuckDB | [issue#26247](https://github.com/duckdb/duckdb/issues/26247) | Bug; fixed in `2.0.0` and up | [REPORT.md](bugs/duckdb/20260929-explain-merge-returning-optimizer-off/REPORT.md) | `1.5.6` |
| DuckDB | [issue#26323](https://github.com/duckdb/duckdb/issues/26323) | Not a bug | [REPORT.md](bugs/duckdb/20261001-recursive-unnest-sibling-zip/REPORT.md) | - |
| MonetDB | Unreported | Bug, duplicate of [issue#7981](https://github.com/MonetDB/MonetDB/issues/7981); fixed in `11.55.9 (Dec2025-SP4)` and up | [REPORT.md](bugs/monetdb/20260928-negated-self-comparison/REPORT.md) | `11.55.7 (Dec2025-SP3)` |
| MonetDB | Unreported | Bug, duplicate of [issue#7982](https://github.com/MonetDB/MonetDB/issues/7982) | [REPORT.md](bugs/monetdb/20261001-range-current-peer-7982/REPORT.md) | `11.55.9 (Dec2025-SP4)`, `11.55.10`, `56.0` |
| MonetDB | Unreported | Bug, duplicate of [issue#7982](https://github.com/MonetDB/MonetDB/issues/7982) | [REPORT.md](bugs/monetdb/20261001-groups-current-peer-7982/REPORT.md) | `11.55.9 (Dec2025-SP4)`, `11.55.10`, `56.0` |
| MonetDB | [issue#8024](https://github.com/MonetDB/MonetDB/issues/8024) | Bug; fixed in `56.0` and up | [REPORT.md](bugs/monetdb/20260905-optimizer-calc-or-typeexception/REPORT.md) | `11.55.10` |
| MonetDB | [issue#8034](https://github.com/MonetDB/MonetDB/issues/8034) | Bug; fixed in `11.55.10` and up | [REPORT.md](bugs/monetdb/20260928-like-concat-orderby-no-resultset/REPORT.md) | `11.55.9 (Dec2025-SP4)` |
| MonetDB | [issue#8035](https://github.com/MonetDB/MonetDB/issues/8035) | Bug; fixed in `11.55.10` and up | [REPORT.md](bugs/monetdb/20260929-alter-date-timestamp-corruption/REPORT.md) | `11.55.9 (Dec2025-SP4)` |
| MonetDB | [issue#8036](https://github.com/MonetDB/MonetDB/issues/8036) | Bug; fixed in `11.55.10` and up | [REPORT.md](bugs/monetdb/20260930-alter-type-transaction-insert-loss/REPORT.md) | `11.55.9 (Dec2025-SP4)` |
| MonetDB | [issue#8037](https://github.com/MonetDB/MonetDB/issues/8037) | Bug; fixed in `11.55.10` and up | [REPORT.md](bugs/monetdb/20260930-alter-varchar-decimal-scale/REPORT.md) | `11.55.9 (Dec2025-SP4)` |
| MonetDB | [issue#8038](https://github.com/MonetDB/MonetDB/issues/8038) | Bug; fixed in `56.0` and up | [REPORT.md](bugs/monetdb/20260930-double-literal-exact-integer/REPORT.md) | `11.55.11 (Dec2025-SP5)` |
| MonetDB | [issue#8040](https://github.com/MonetDB/MonetDB/issues/8040) | Bug; fixed in `11.55.7 (Dec2025-SP3)` and up | [REPORT.md](bugs/monetdb/20261007-constant-column-3vl-8040/REPORT.md) | `11.55.5 (Dec2025-SP2)` |
| MonetDB | [issue#8041](https://github.com/MonetDB/MonetDB/issues/8041) | Bug; fixed in `11.55.7 (Dec2025-SP3)` and up | [REPORT.md](bugs/monetdb/20261007-not-and-or-where-rows-dropped-8041/REPORT.md) | `11.55.5 (Dec2025-SP2)` |
| MonetDB | [issue#8042](https://github.com/MonetDB/MonetDB/issues/8042) | Bug; fixed in `11.55.10` and up | [REPORT.md](bugs/monetdb/20261007-selflike-not-orderby-no-resultset/REPORT.md) | `11.55.9 (Dec2025-SP4)` |
| MySQL | Unreported | Bug, duplicate of [issue#117847](https://bugs.mysql.com/bug.php?id=117847) | [REPORT.md](bugs/mysql/20261007-nullif-is-null-inverted/REPORT.md) | `9.7.4` |
| MySQL | Unreported | Bug, duplicate of [MDEV-41347](https://jira.mariadb.org/browse/MDEV-41347) | [REPORT.md](bugs/mysql/20261007-nullsafe-equal-expression-unique-index-loses-rows/REPORT.md) | `9.7.4` |
| MariaDB | Unreported | Bug, duplicate of [MDEV-41347](https://jira.mariadb.org/browse/MDEV-41347) | [REPORT.md](bugs/mariadb/20261007-nullsafe-equal-expression-unique-index-loses-rows/REPORT.md) | `11.8.9` |
