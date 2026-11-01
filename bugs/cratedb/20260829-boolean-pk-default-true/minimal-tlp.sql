-- 最小 WHERE/TLP 复现：完整查询有 2 行，三个互斥分支合计只有 1 行。
CREATE TABLE tlp_t0 (
  c0 INTEGER,
  PRIMARY KEY(c0)
) WITH (column_policy = 'strict');

CREATE TABLE tlp_t1 (
  c0 BOOLEAN DEFAULT TRUE,
  c1 INTEGER,
  PRIMARY KEY(c0)
) WITH (column_policy = 'strict');

INSERT INTO tlp_t1(c1) VALUES (1);
INSERT INTO tlp_t1(c0, c1) VALUES (TRUE, 2);
INSERT INTO tlp_t0(c0) VALUES (1);
REFRESH TABLE tlp_t0, tlp_t1;

SELECT COUNT(*) FROM tlp_t0, tlp_t1;                         -- 2
SELECT COUNT(*) FROM tlp_t0, tlp_t1 WHERE tlp_t1.c0;         -- 0
SELECT COUNT(*) FROM tlp_t0, tlp_t1 WHERE NOT tlp_t1.c0;     -- 1
SELECT COUNT(*) FROM tlp_t0, tlp_t1 WHERE tlp_t1.c0 IS NULL; -- 0
