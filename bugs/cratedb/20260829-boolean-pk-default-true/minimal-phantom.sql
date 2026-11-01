-- CrateDB 6.4.2 正确性问题：BOOLEAN 主键列使用 DEFAULT TRUE。
-- 通过默认值写入的行无法被常规布尔谓词匹配。
-- 预期 WHERE c0 返回 1；实际为 0，WHERE c0 = TRUE 也为 0。
-- 但 WHERE c0 IS TRUE 返回 1，说明不同谓词路径结果不一致。
CREATE TABLE mini2 (c0 BOOLEAN DEFAULT TRUE, c1 VARCHAR(500), PRIMARY KEY(c0)) WITH (number_of_replicas = 0);
INSERT INTO mini2 (c1) VALUES ('');
REFRESH TABLE mini2;
SELECT COUNT(*) AS total FROM mini2;          -- 1
SELECT COUNT(*) AS bare FROM mini2 WHERE c0;  -- 0
SELECT COUNT(*) AS eq FROM mini2 WHERE c0 = TRUE;   -- 0
SELECT COUNT(*) AS is_true FROM mini2 WHERE c0 IS TRUE;  -- 1
