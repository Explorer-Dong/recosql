-- C5: MySQL 8.0.45 - NULLIF(...) IS NULL matches rows whose projection shows a non-NULL value
-- MySQL 8.0.45: wrong. MariaDB 11.8.6 / TiDB 8.5.7 / 8.5.8: correct.
CREATE TABLE tt (c0 VARCHAR(20));
INSERT INTO tt VALUES ('0'), (NULL);

-- the NULLIF expression evaluates to 1 (TRUE) for BOTH rows:
SELECT c0, (c0 % true) * 1, NULLIF(CEIL(false) > -1558256469, (c0 % true) * 1) FROM tt;
-- (('0', 0.0, 1), (NULL, NULL, 1))

-- but the IS NULL filter matches BOTH rows:
SELECT COUNT(*) FROM tt WHERE NULLIF(CEIL(false) > -1558256469, (c0 % true) * 1) IS NULL;
-- actual 2, expected 0

-- the same predicate also satisfies IS TRUE (2 rows) - it is TRUE and NULL at once
SELECT COUNT(*) FROM tt WHERE NULLIF(CEIL(false) > -1558256469, (c0 % true) * 1) IS TRUE;

-- the observed behavior equals the INVERTED rewrite NOT (a <=> b):
SELECT COUNT(*) FROM tt WHERE NOT (CEIL(false) > -1558256469 <=> ((c0 % true) * 1));  -- 2
-- while the correct rewrite (a <=> b) gives 0.
