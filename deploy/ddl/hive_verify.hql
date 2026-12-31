-- =====================================================================
-- 数仓分区注册 + 校验 + 分区裁剪演示（报告第 8 章素材）
-- 执行：docker compose -f deploy/docker-compose.dw.yml run --rm hive -f /ddl/hive_verify.hql
-- =====================================================================
USE seckill_dw;

-- Spark 直接写 HDFS 目录，分区的元数据需要 Hive 侧补登记
MSCK REPAIR TABLE dwd_order_detail;
MSCK REPAIR TABLE dwd_user_behavior;
MSCK REPAIR TABLE dws_sku_sale_1d;
MSCK REPAIR TABLE ads_gmv_report;
MSCK REPAIR TABLE ads_funnel;
MSCK REPAIR TABLE ads_category_rank;

-- 分区清单：应为 28 天（2025-11-01 ~ 2025-11-28）
SHOW PARTITIONS dwd_order_detail;

-- 说明：本容器的 Hive 只承担"元数据 + DDL + 执行计划"，
-- 真正的批处理由 Spark SQL 跑在同一个 LOCATION 上（deploy/spark/dw_query.py），
-- 这样 16G 单机不用再起 YARN 也能演示数仓分层与分区裁剪。

-- 分区裁剪证据：同一份 SQL，带 dt 条件时执行计划只列出 1 个分区目录
EXPLAIN
SELECT category, SUM(price * quantity) AS gmv
FROM dwd_order_detail
WHERE dt='2025-11-20'
GROUP BY category;

-- 对照：不写 dt 条件时执行计划会列出全部 362 个分区目录
EXPLAIN
SELECT category, SUM(price * quantity) AS gmv
FROM dwd_order_detail
GROUP BY category;
