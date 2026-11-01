CREATE TABLE t(s VARCHAR(10));
INSERT INTO t VALUES ('x');

-- Control: one row containing TRUE.
SELECT CAST(s LIKE s AS VARCHAR(5)) <> (s || s || s) FROM t;

-- Control: a shorter concatenation also returns one TRUE row with ORDER BY.
SELECT CAST(s LIKE s AS VARCHAR(5)) <> (s || s) FROM t ORDER BY s;

-- Candidate: same input and expression as the first control, now ordered.
SELECT CAST(s LIKE s AS VARCHAR(5)) <> (s || s || s) FROM t ORDER BY s;
