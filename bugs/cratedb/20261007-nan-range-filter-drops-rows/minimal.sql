-- C1: CrateDB NaN rows silently dropped by range filters
-- Affected: 6.4.2 / 6.4.3 / 6.4.5 / nightly 6.5.0-SNAPSHOT (build 8d49e51)

CREATE TABLE t (x DOUBLE);
INSERT INTO t VALUES (CAST('NaN' AS DOUBLE)), (1e16), (1.0);
REFRESH TABLE t;

-- projection says the NaN row satisfies the predicate (consistent with NaN sorting last)
SELECT x, x > 1e15 FROM t ORDER BY 1;
-- [[1.0, false], [1e+16, true], [NaN, true]]

-- but the indexed range filter drops it
SELECT COUNT(*) FROM t WHERE x > 1e15;                  -- 1, expected 2
SELECT x FROM t WHERE x > 1e15 ORDER BY 1;              -- NaN row missing

-- TLP partition loses the NaN row entirely
SELECT id FROM t WHERE x > 1e15 UNION ALL SELECT id FROM t WHERE x <= 1e15 ORDER BY 1;
-- NaN row in neither branch

-- non-filter evaluation paths all INCLUDE the NaN row
SELECT x FROM t WHERE (x > 1e15) IS TRUE ORDER BY 1;    -- includes NaN row
SELECT x FROM t WHERE NOT (x > 1e15) ORDER BY 1;        -- includes NaN row (wrong)
SELECT x FROM t WHERE CASE WHEN x > 1e15 THEN TRUE ELSE FALSE END ORDER BY 1;  -- includes NaN row
