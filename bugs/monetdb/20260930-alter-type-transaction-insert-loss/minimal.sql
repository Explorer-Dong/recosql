-- Phase 1: connect to a fresh MonetDB database and execute this block on connection A.
CREATE TABLE t(x INTEGER);
START TRANSACTION;
ALTER TABLE t ALTER COLUMN x BIGINT;
INSERT INTO t VALUES(2);
SELECT COUNT(*) FROM t;
COMMIT;

-- Stop here and close connection A. Do not run Phase 2 in this session.
-- Phase 2: open a NEW connection B to the same database, then execute:
-- SELECT COUNT(*) FROM t;
-- The fresh-connection query returns 0 in the saved matrix.
-- In the separate pymonetdb 1.9.1 per-statement replay, querying after COMMIT
-- on connection A returned 1; closing A and querying on connection B returned 0.
