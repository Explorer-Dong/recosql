-- CrateDB 6.4.2/6.4.3/nightly-6.5.0-2026-08-31: ORDER BY 把 REAL/DOUBLE 的 Infinity 读成 NULL。
-- 3 条业务语句 + 两个查询；无需索引、无需多行、无需数据竞争（规划/读取路径问题）。
-- 来源：attrib1 frozen 配置组 s20261201 的 TLP 内容不匹配（t8 丢失 [Infinity] 行），
-- experiment 20260831-202839_attrib1_crate_s20261201_frozen；205 条语句整体回放后在全新容器最小化。
CREATE TABLE m(c0 REAL);
INSERT INTO m VALUES (CAST('Infinity' AS REAL));
REFRESH TABLE m;
SELECT c0 FROM m;              -- 正确：Infinity
SELECT c0 FROM m ORDER BY c0;  -- 错误：NULL（Infinity 行变成 NULL 行）
