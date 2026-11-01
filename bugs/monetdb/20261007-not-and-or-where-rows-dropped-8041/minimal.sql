-- C3: MonetDB - WHERE NOT (x AND y) OR z silently drops rows whose predicate is TRUE
-- Affected: 11.55.1 (Dec2025): drops 2 of 4 rows; 11.55.5 (SP2): drops 1 row.
-- Correct on 11.53.3 (Mar2025), 11.55.7 (SP3) and dev 56.0.
CREATE TABLE m1 (a INTEGER, b INTEGER, s VARCHAR(8));
INSERT INTO m1 VALUES (1,1,'x'),(2,NULL,'y'),(NULL,3,NULL),(NULL,NULL,'z');

-- scalar projection of the same predicate: TRUE for every row on ALL versions (correct)
SELECT NOT (a = 1 AND b = 2) OR a IS NULL FROM m1;

-- but the WHERE filter drops TRUE rows:
SELECT a, b, s FROM m1 WHERE NOT (a = 1 AND b = 2) OR a IS NULL;
-- 11.53.3 / SP3 / dev: 4 rows (correct)
-- 11.55.1: 2 rows  -- (NULL,3,NULL) and (NULL,NULL,'z') only; (1,1,'x') and (2,NULL,'y') lost
-- 11.55.5: 3 rows  -- (2,NULL,'y') lost

-- related value corruption on 11.55.5 (SP2):
-- SELECT (s LIKE s) = (NOT (a = 1 AND b = 1)) FROM m1;
-- row (2,NULL,'y'): expected TRUE ('y' LIKE 'y' is TRUE; NOT(FALSE AND NULL) is TRUE),
-- SP2 returns NULL.
