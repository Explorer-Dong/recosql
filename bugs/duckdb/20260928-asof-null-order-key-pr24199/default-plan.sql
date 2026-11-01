CREATE TABLE l(k INTEGER, ts INTEGER);
CREATE TABLE r(k INTEGER, ts INTEGER);
INSERT INTO l VALUES (1, NULL);
INSERT INTO r VALUES (1, 1);
INSERT INTO l SELECT 2, CAST(i AS INTEGER) FROM range(64) t(i);
INSERT INTO r SELECT 2, CAST(i AS INTEGER) FROM range(64) t(i);

-- Default optimizer settings; each k=2 row has exactly one latest match.
-- The k=1 row cannot match because NULL >= 1 is not true.
SELECT COUNT(*) AS total,
       COUNT(*) FILTER (WHERE l.k=1) AS null_probe_matches
FROM l ASOF JOIN r ON l.k=r.k AND l.ts>=r.ts;

-- Independent SQL control: expected total=64, null_probe_matches=0.
SELECT COUNT(*) AS total,
       COUNT(*) FILTER (WHERE l.k=1) AS null_probe_matches
FROM l JOIN LATERAL (
  SELECT * FROM r
  WHERE l.k=r.k AND l.ts>=r.ts
  ORDER BY r.ts DESC LIMIT 1
) r ON TRUE;
