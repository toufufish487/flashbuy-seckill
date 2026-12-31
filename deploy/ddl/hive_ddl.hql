-- =====================================================================
-- 秒杀系统 Hive 数仓 DDL（Hive 3.1，HDFS 存储）
-- 分层：ODS（原始）→ DWD（清洗宽表）→ DWS（轻度汇总）→ ADS（报表）
-- 设计要点：
--   1) ODS 存原始 CSV/JSON，按 dt 分区，保证"可重放"
--   2) DWD 用 Parquet + Snappy：列存 + 分区裁剪是全量扫描提速的关键
--   3) 演示"分区裁剪"：对比 WHERE dt='2025-11-20' 与全表扫描的
--      EXPLAIN 输入文件数（报告 8 章直接引用）
-- 执行：hive -f hive_ddl.hql
-- =====================================================================

CREATE DATABASE IF NOT EXISTS seckill_dw;
USE seckill_dw;

-- ---------------------------------------------------------------------
-- ODS 1：订单原始表（来自 MySQL orders.csv，原样落地，不做加工）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ods_orders (
  order_no     BIGINT,
  user_id      BIGINT,
  activity_id  BIGINT,
  quantity     INT,
  amount       DECIMAL(12,2),
  status       TINYINT,
  payment_type STRING,
  installments INT,
  create_time  STRING
)
PARTITIONED BY (dt STRING)
ROW FORMAT SERDE 'org.apache.hadoop.hive.serde2.OpenCSVSerde'
STORED AS TEXTFILE
LOCATION '/seckill/ods/orders'
TBLPROPERTIES ('skip.header.line.count'='1');

-- ---------------------------------------------------------------------
-- ODS 2：订单明细原始表
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ods_order_item (
  order_no      BIGINT,
  item_seq      INT,
  sku_id        BIGINT,
  category      STRING,
  price         DECIMAL(10,2),
  quantity      INT,
  freight_value DECIMAL(10,2),
  seller_id     STRING
)
PARTITIONED BY (dt STRING)
ROW FORMAT SERDE 'org.apache.hadoop.hive.serde2.OpenCSVSerde'
STORED AS TEXTFILE
LOCATION '/seckill/ods/order_item'
TBLPROPERTIES ('skip.header.line.count'='1');

-- ---------------------------------------------------------------------
-- ODS 3：用户行为原始表（Kafka 消费落 HDFS，按天分区）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ods_user_behavior (
  event_id   BIGINT,
  event_time BIGINT COMMENT 'epoch 秒',
  user_id    BIGINT,
  sku_id     BIGINT,
  event_type STRING COMMENT 'view/cart/purchase/seckill_click',
  session_id BIGINT
)
PARTITIONED BY (dt STRING)
ROW FORMAT SERDE 'org.apache.hadoop.hive.serde2.OpenCSVSerde'
STORED AS TEXTFILE
LOCATION '/seckill/ods/user_behavior'
TBLPROPERTIES ('skip.header.line.count'='1');

-- ---------------------------------------------------------------------
-- DWD：订单明细宽表（Spark 清洗后写入，Parquet + Snappy）
--      列存意味着漏斗/类目统计只需扫 price、category 等少数列
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS dwd_order_detail (
  order_no      BIGINT,
  user_id       BIGINT,
  activity_id   BIGINT,
  sku_id        BIGINT,
  category      STRING,
  price         DECIMAL(10,2),
  quantity      INT,
  freight_value DECIMAL(10,2),
  amount        DECIMAL(12,2),
  status        TINYINT,
  payment_type  STRING,
  create_time   TIMESTAMP,
  is_seckill    INT COMMENT '1=秒杀单 0=日常单'
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/dwd/order_detail'
TBLPROPERTIES ('parquet.compression'='SNAPPY');

-- ---------------------------------------------------------------------
-- DWD：行为日志清洗表（事件时间转为日期分区）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS dwd_user_behavior (
  event_id   BIGINT,
  user_id    BIGINT,
  sku_id     BIGINT,
  event_type STRING,
  session_id BIGINT,
  event_ts   TIMESTAMP
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/dwd/user_behavior'
TBLPROPERTIES ('parquet.compression'='SNAPPY');

-- ---------------------------------------------------------------------
-- DWS：SKU 日销售汇总（ML 热度预测的特征来源）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS dws_sku_sale_1d (
  sku_id       BIGINT,
  category     STRING,
  paid_orders  INT,
  gmv          DECIMAL(16,2),
  view_cnt     BIGINT,
  cart_cnt     BIGINT,
  ctr          DOUBLE COMMENT '加购率 = cart / view'
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/dws/sku_sale_1d'
TBLPROPERTIES ('parquet.compression'='SNAPPY');

-- ---------------------------------------------------------------------
-- ADS 1：GMV 日报（回写 MySQL ads_gmv_report，供前端直查）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ads_gmv_report (
  gmv         DECIMAL(16,2),
  paid_orders INT
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/ads/gmv_report';

-- ---------------------------------------------------------------------
-- ADS 2：转化漏斗（浏览→加购→购买）
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ads_funnel (
  view_cnt     BIGINT,
  cart_cnt     BIGINT,
  purchase_cnt BIGINT,
  view2cart    DOUBLE,
  cart2buy     DOUBLE
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/ads/funnel';

-- ---------------------------------------------------------------------
-- ADS 3：类目销售榜
-- ---------------------------------------------------------------------
CREATE EXTERNAL TABLE IF NOT EXISTS ads_category_rank (
  category    STRING,
  gmv         DECIMAL(16,2),
  paid_orders INT,
  rk          INT
)
PARTITIONED BY (dt STRING)
STORED AS PARQUET
LOCATION '/seckill/ads/category_rank';

-- 常用查询示例（报告可直接引用）：
--   分区裁剪：SELECT category, SUM(price*quantity) FROM dwd_order_detail
--             WHERE dt='2025-11-20' GROUP BY category;
--   漏斗    ：SELECT dt, SUM(event_type='view'), SUM(event_type='cart'),
--                    SUM(event_type='purchase')
--             FROM dwd_user_behavior GROUP BY dt;
