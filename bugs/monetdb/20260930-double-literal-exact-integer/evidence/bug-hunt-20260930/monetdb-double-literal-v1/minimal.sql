-- Both inputs denote the exactly representable integer 2^53 - 1.
SELECT
  CAST(CAST(9007199254740991.0 AS DOUBLE) AS BIGINT) AS from_decimal_literal,
  CAST(CAST(9007199254740991 AS DOUBLE) AS BIGINT) AS from_integer_literal;
-- Observed on Dec2025, SP2, SP3 and a saved local dev build:
-- 9007199254740990, 9007199254740991
