CREATE TABLE wdata (
  p INTEGER NOT NULL,
  rid INTEGER NOT NULL,
  ordv INTEGER NOT NULL,
  lookback INTEGER NOT NULL,
  val INTEGER
);

INSERT INTO wdata VALUES
  (0, 1, 1, 0, 10),
  (0, 2, 2, 1, 20),
  (0, 3, 2, 2, NULL),
  (0, 4, 4, 2, 40),
  (0, 5, 7, 1, 50),
  (0, 6, 7, 0, 60),
  (0, 7, 9, 3, 70),
  (1, 8, 1, 1, 5),
  (1, 9, 1, 0, NULL),
  (1, 10, 3, 2, 15),
  (1, 11, 6, 2, 25),
  (1, 12, 8, 1, 35);
SELECT rid,
       SUM(val) OVER (PARTITION BY p ORDER BY ordv GROUPS BETWEEN CURRENT ROW AND CURRENT ROW) AS s,
       COUNT(*) OVER (PARTITION BY p ORDER BY ordv GROUPS BETWEEN CURRENT ROW AND CURRENT ROW) AS n
FROM wdata
ORDER BY p, ordv, rid;
