CREATE TABLE t (d DATE);
INSERT INTO t VALUES (DATE '2024-02-29');

-- Control: conversion before changing the column type is correct.
SELECT CAST(d AS TIMESTAMP) FROM t;

ALTER TABLE t ALTER COLUMN d TIMESTAMP;

-- Expected: 2024-02-29 00:00:00. Actual on 11.55.7: -4712-01-00 00:00:02.586685.
SELECT CAST(d AS VARCHAR(40)) FROM t;
