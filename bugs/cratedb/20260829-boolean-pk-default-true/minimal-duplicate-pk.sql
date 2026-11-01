-- 同一根因：通过 DEFAULT 写入的主键值没有参与后续唯一性检查，
-- 因此再次显式插入 TRUE 后会出现两个相同主键。
CREATE TABLE chain (c0 BOOLEAN DEFAULT TRUE, c1 VARCHAR(500), PRIMARY KEY(c0)) WITH (number_of_replicas = 0);
INSERT INTO chain (c1) VALUES ('default-row');
REFRESH TABLE chain;
INSERT INTO chain (c0, c1) VALUES (TRUE, 'explicit-row');
REFRESH TABLE chain;
SELECT c0, c1 FROM chain;  -- 2 rows, both PK = TRUE
SELECT COUNT(*) AS total FROM chain;        -- 2
SELECT COUNT(*) AS visible FROM chain WHERE c0;  -- 1
