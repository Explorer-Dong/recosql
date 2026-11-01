-- C4: UNIQUE-indexed column + <=> with non-literal NULL expression loses rows
-- Affected: MySQL 8.0.45, MariaDB 11.8.6 (TiDB 8.5.x NOT affected)
CREATE TABLE t (c0 INT NOT NULL, c1 INT DEFAULT NULL, UNIQUE KEY uq (c1));
INSERT INTO t VALUES (1,NULL),(2,NULL),(3,NULL);
SELECT COUNT(*) FROM t WHERE c1 <=> ((~ NULL));          -- actual 1, expected 3
SELECT COUNT(*) FROM t WHERE c1 <=> (CONCAT(NULL));      -- actual 1, expected 3
SELECT COUNT(*) FROM t WHERE c1 <=> NULL;                -- 3, correct (literal NULL is fine)
SELECT COUNT(*) FROM t IGNORE INDEX (uq) WHERE c1 <=> ((~ NULL)); -- 3, correct without index
