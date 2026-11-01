-- C2: MonetDB - self-LIKE = NOT(...) comparison + ORDER BY => no result set, no error
-- Affected: 11.55.1 / 11.55.5 / 11.55.7 / dev 56.0; correct on 11.53.3
CREATE TABLE mz (a INTEGER);
INSERT INTO mz VALUES (1),(2),(NULL);
SELECT (a LIKE a) = (NOT (a = 1)) FROM mz ORDER BY a;
-- expected 3 rows (FALSE / TRUE / NULL); actual: no result set at all
-- (pymonetdb: "query didn't result in a resultset"; mclient prints no result table)

-- control: same query without ORDER BY returns the correct rows
SELECT (a LIKE a) = (NOT (a = 1)) FROM mz;
