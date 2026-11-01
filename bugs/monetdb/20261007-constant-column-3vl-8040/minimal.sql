-- C6: MonetDB 11.55.1/11.55.5 - constant AND column evaluates wrong (3VL broken)
-- Affected: 11.55.1 (Dec2025), 11.55.5 (SP2). Correct on 11.53.3, 11.55.7 (SP3), dev.
CREATE TABLE mt (id INT, c4 BOOLEAN);
INSERT INTO mt VALUES (1, TRUE), (2, FALSE), (3, NULL);

SELECT c4, FALSE AND c4, NULL AND c4, TRUE AND c4 FROM mt ORDER BY id;
-- 11.53.3 / SP3 / dev (correct):
--   (TRUE,  FALSE, NULL, TRUE), (FALSE, FALSE, FALSE, FALSE), (NULL, FALSE, NULL, NULL)
-- 11.55.1 / 11.55.5 (wrong):
--   row id=1 (c4 = TRUE):  FALSE AND TRUE -> TRUE (expected FALSE)
--                          NULL  AND TRUE -> TRUE (expected NULL)
--   pattern matches the constant being replaced by the column operand
--   (FALSE AND c4 behaves like c4 AND c4)
