CREATE TABLE l(k INTEGER, ts INTEGER);
CREATE TABLE r(k INTEGER, ts INTEGER);
INSERT INTO l VALUES (1, NULL);
INSERT INTO r VALUES (1, 1);

-- NULL >= 1 evaluates to NULL, so the join has no qualifying pair.
SELECT NULL::INTEGER >= 1 AS predicate;

PRAGMA enable_optimizer;
SELECT COUNT(*) AS matches, MAX(r.ts) AS matched_ts
FROM l ASOF JOIN r ON l.k = r.k AND l.ts >= r.ts;

PRAGMA disable_optimizer;
SELECT COUNT(*) AS matches, MAX(r.ts) AS matched_ts
FROM l ASOF JOIN r ON l.k = r.k AND l.ts >= r.ts;

-- Independent SQL control, also executed with the optimizer disabled.
SELECT COUNT(*) AS matches, MAX(r.ts) AS matched_ts
FROM l JOIN LATERAL (
  SELECT * FROM r
  WHERE l.k = r.k AND l.ts >= r.ts
  ORDER BY r.ts DESC LIMIT 1
) r ON TRUE;
