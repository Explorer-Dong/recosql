-- Run in a fresh MonetDB database. The two cases use separate tables so the
-- expected failure in the second ALTER does not affect the first case.

-- Case 1: ALTER succeeds but applies DECIMAL scale incorrectly.
CREATE TABLE t_integer_text (k VARCHAR(16));
INSERT INTO t_integer_text VALUES ('7');
SELECT CAST(k AS DECIMAL(10,4)) FROM t_integer_text;
ALTER TABLE t_integer_text ALTER COLUMN k DECIMAL(10,4);
SELECT k FROM t_integer_text;
SELECT data_type, numeric_precision, numeric_scale
FROM information_schema.columns
WHERE table_name = 't_integer_text' AND column_name = 'k';

-- Case 2: CAST accepts the decimal text, while ALTER fails and leaves the
-- column unchanged.
CREATE TABLE t_fractional_text (k VARCHAR(16));
INSERT INTO t_fractional_text VALUES ('7.5000');
SELECT CAST(k AS DECIMAL(10,4)) FROM t_fractional_text;
ALTER TABLE t_fractional_text ALTER COLUMN k DECIMAL(10,4);
SELECT k FROM t_fractional_text;
SELECT data_type, numeric_precision, numeric_scale
FROM information_schema.columns
WHERE table_name = 't_fractional_text' AND column_name = 'k';
