-- C7: CrateDB multi-row INSERT silently drops rows that fail row-level validation
-- Affected: 6.4.2 / 6.4.5 / nightly 6.5.0-SNAPSHOT (build 8d49e51)
CREATE TABLE t (id INT, v FLOAT_VECTOR(2));
INSERT INTO t VALUES (1, [1.0, 2.0]), (2, [CAST('NaN' AS DOUBLE), 0.0]);
-- HTTP 200, rowcount=1 ... but row 2 is silently dropped. Expected: the statement
-- fails with the same SQLParseException the single-row insert raises:
INSERT INTO t VALUES (2, [CAST('NaN' AS DOUBLE), 0.0]);
-- (single-row form correctly returns HTTP 400 SQLParseException)

-- same class with a NOT NULL violation:
CREATE TABLE t2 (id INT, n INT NOT NULL);
INSERT INTO t2 VALUES (1, NULL), (2, 5);
-- HTTP 200, rowcount=1: row 1 (NOT NULL violation) silently dropped; only id=2 lands.
-- Single-row INSERT INTO t2 VALUES (9, NULL); correctly fails with 400.
