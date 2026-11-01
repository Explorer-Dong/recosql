CREATE TABLE t(x INT);
INSERT INTO t VALUES (1);

SELECT x > x AS direct, NOT (x > x) AS negated FROM t;
SELECT x FROM t WHERE NOT (NOT (x > x));
