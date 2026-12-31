-- =====================================================================
-- 秒杀系统 MySQL DDL（MySQL 8.0，InnoDB，utf8mb4）
-- 对应 generated/ 下的 CSV：product / customer / seckill_activity /
--   seckill_item / orders / order_item
-- 设计要点：
--   1) orders.order_no 为单调键（epoch_ms*10000+seq），聚簇索引尾部插入
--      ——这是"单调键倾斜"实验的观察对象
--   2) order_idempotent 的唯一索引是"防重复下单"的最后一道闸门
--      （Kafka 至少一次投递必然产生重复消息，只能靠它兜底）
--   3) 订单主表不冗余 sku（一单多件），明细表冗余 category 做宽表，减少 JOIN
-- 执行：mysql -h127.0.0.1 -P3306 -uroot -p < mysql_schema.sql
-- =====================================================================

CREATE DATABASE IF NOT EXISTS seckill
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE seckill;

-- ---------------------------------------------------------------------
-- 1. 商品表（20 万行，M2 检索回源 + ES 数据源）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS product (
  sku_id     BIGINT       NOT NULL COMMENT '商品ID（热点 Key 载体）',
  title      VARCHAR(128) NOT NULL COMMENT '商品标题',
  category   VARCHAR(64)  NOT NULL COMMENT '类目（Olist 真实分布）',
  price      DECIMAL(10,2) NOT NULL COMMENT '定价（按类目真实成交价采样）',
  weight_g   INT          NULL,
  seller_id  VARCHAR(64)  NOT NULL,
  PRIMARY KEY (sku_id),
  KEY idx_category (category),
  KEY idx_seller (seller_id)
) ENGINE=InnoDB COMMENT='商品维度表';

-- ---------------------------------------------------------------------
-- 2. 用户表（50 万行）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS customer (
  user_id       BIGINT     NOT NULL,
  state         VARCHAR(8) NULL COMMENT '州（沿用 Olist 真实地域分布）',
  register_time BIGINT     NULL COMMENT '注册时间（epoch 秒）',
  PRIMARY KEY (user_id)
) ENGINE=InnoDB COMMENT='用户维度表';

-- ---------------------------------------------------------------------
-- 3. 秒杀活动 / 活动商品（Redis 库存预热的数据来源）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS seckill_activity (
  activity_id BIGINT NOT NULL,
  start_ts    BIGINT NOT NULL COMMENT '活动开始（epoch 秒）',
  end_ts      BIGINT NOT NULL,
  PRIMARY KEY (activity_id),
  KEY idx_start (start_ts)
) ENGINE=InnoDB COMMENT='秒杀活动（500 场/年）';

CREATE TABLE IF NOT EXISTS seckill_item (
  id          BIGINT NOT NULL AUTO_INCREMENT,
  activity_id BIGINT NOT NULL,
  sku_id      BIGINT NOT NULL,
  stock       INT    NOT NULL COMMENT '活动库存 100-300（Redis 预热初始值）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_act_sku (activity_id, sku_id),
  KEY idx_sku (sku_id)
) ENGINE=InnoDB COMMENT='活动商品（每场 20 个 SKU）';

-- ---------------------------------------------------------------------
-- 4. 订单主表（约 193 万行）
--    注意：主键即单调 order_no，InnoDB 聚簇索引会让插入集中在最右页，
--    这是报告中"单调键 → 尾部页争用"实验的直接证据来源。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orders (
  order_no     BIGINT       NOT NULL COMMENT '单调键：epoch_ms*10000+同毫秒序号',
  user_id      BIGINT       NOT NULL,
  activity_id  BIGINT       NOT NULL DEFAULT 0 COMMENT '0=日常单，>0=秒杀场次',
  quantity     INT          NOT NULL COMMENT '本单商品件数',
  amount       DECIMAL(12,2) NOT NULL COMMENT '应付总额（含运费）',
  status       TINYINT      NOT NULL DEFAULT 0 COMMENT '0创建 1支付 2取消 3超时',
  payment_type VARCHAR(24)  NULL,
  installments INT          NULL,
  create_time  DATETIME     NOT NULL,
  PRIMARY KEY (order_no),
  KEY idx_user (user_id),
  KEY idx_act_status (activity_id, status),
  KEY idx_create_time (create_time)
) ENGINE=InnoDB COMMENT='订单主表';

-- ---------------------------------------------------------------------
-- 5. 订单明细表（约 373 万行，冗余 category 形成宽表）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS order_item (
  order_no      BIGINT       NOT NULL,
  item_seq      INT          NOT NULL COMMENT '单内序号',
  sku_id        BIGINT       NOT NULL,
  category      VARCHAR(64)  NULL COMMENT '冗余类目，避免统计时 JOIN 商品表',
  price         DECIMAL(10,2) NOT NULL,
  quantity      INT          NOT NULL DEFAULT 1,
  freight_value DECIMAL(10,2) NULL,
  seller_id     VARCHAR(64)  NULL,
  PRIMARY KEY (order_no, item_seq),
  KEY idx_sku (sku_id),
  KEY idx_category (category)
) ENGINE=InnoDB COMMENT='订单明细表';

-- ---------------------------------------------------------------------
-- 6. 幂等表：防重复下单的存储层闸门
--    uk_req   ：前端请求号去重（网络重试/刷新重复提交）
--    uk_idem  ：同一用户在同一活动对同一 SKU 只能成交一件（限购）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS order_idempotent (
  id          BIGINT      NOT NULL AUTO_INCREMENT,
  request_id  VARCHAR(64) NOT NULL COMMENT '前端请求号（去重键）',
  user_id     BIGINT      NOT NULL,
  activity_id BIGINT      NOT NULL,
  sku_id      BIGINT      NOT NULL,
  order_no    BIGINT      NULL COMMENT '关联订单（落库后回填）',
  create_time DATETIME    NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_req (request_id),
  UNIQUE KEY uk_idem (user_id, sku_id, activity_id),
  KEY idx_order (order_no)
) ENGINE=InnoDB COMMENT='下单幂等表';

-- ---------------------------------------------------------------------
-- 7. 库存流水（M3 对账：初始库存 - 支付单数 = Redis 余量 的核对依据）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS stock_log (
  id          BIGINT   NOT NULL AUTO_INCREMENT,
  activity_id BIGINT   NOT NULL,
  sku_id      BIGINT   NOT NULL,
  order_no    BIGINT   NULL,
  delta       INT      NOT NULL COMMENT '扣减为负，回补为正',
  reason      VARCHAR(16) NOT NULL COMMENT 'deduct / restore / fix',
  create_time DATETIME NOT NULL,
  PRIMARY KEY (id),
  KEY idx_act_sku (activity_id, sku_id),
  KEY idx_order (order_no)
) ENGINE=InnoDB COMMENT='库存流水表';

-- ---------------------------------------------------------------------
-- 8. 对账差异表（M3 输出，演示时 SELECT 应为空）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS reconcile_diff (
  id          BIGINT      NOT NULL AUTO_INCREMENT,
  check_date  DATE        NOT NULL,
  check_type  VARCHAR(32) NOT NULL COMMENT 'stock / snapshot / message / timeout',
  biz_key     VARCHAR(64) NOT NULL COMMENT '订单号或 activity:sku',
  expect_val  VARCHAR(64) NULL,
  actual_val  VARCHAR(64) NULL,
  fixed       TINYINT     NOT NULL DEFAULT 0 COMMENT '是否已自动补偿',
  create_time DATETIME    NOT NULL,
  PRIMARY KEY (id),
  KEY idx_date_type (check_date, check_type)
) ENGINE=InnoDB COMMENT='对账差异清单';

-- ---------------------------------------------------------------------
-- 9. 数仓 ADS 回写表（Hive 日报回流，供前端报表直接查，避免打 Hive）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS ads_gmv_report (
  dt          DATE         NOT NULL,
  gmv         DECIMAL(16,2) NOT NULL,
  paid_orders INT          NOT NULL,
  sku_top     VARCHAR(128) NULL COMMENT '当日销量 Top SKU（JSON）',
  PRIMARY KEY (dt)
) ENGINE=InnoDB COMMENT='GMV 日报（ADS 回写）';

-- 转化漏斗：浏览 → 加购 → 购买（ADS，来自 Hive dwd_user_behavior）
CREATE TABLE IF NOT EXISTS ads_funnel (
  dt           DATE        NOT NULL,
  view_cnt     BIGINT      NOT NULL,
  cart_cnt     BIGINT      NOT NULL,
  purchase_cnt BIGINT      NOT NULL,
  view2cart    DECIMAL(10,6) NULL COMMENT '加购率 = cart/view',
  cart2buy     DECIMAL(10,6) NULL COMMENT '成交率 = purchase/cart',
  PRIMARY KEY (dt)
) ENGINE=InnoDB COMMENT='转化漏斗（ADS 回写）';

-- 类目销售榜（ADS，按当日 GMV 降序，rk=1 为榜首）
CREATE TABLE IF NOT EXISTS ads_category_rank (
  dt          DATE         NOT NULL,
  category    VARCHAR(64)  NOT NULL,
  gmv         DECIMAL(16,2) NOT NULL,
  paid_orders INT          NOT NULL,
  rk          INT          NOT NULL,
  PRIMARY KEY (dt, category),
  KEY idx_rk (dt, rk)
) ENGINE=InnoDB COMMENT='类目销售榜（ADS 回写）';

-- ---------------------------------------------------------------------
-- 10. 实时大屏结果表（M4，Flink SQL 1 分钟滚动窗口写入）
--     大屏只读这张表，绝不回查订单主表，避免在线交易被分析查询拖慢
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rt_gmv_1m (
  window_end  DATETIME     NOT NULL,
  gmv         DECIMAL(16,2) NOT NULL,
  paid_orders BIGINT       NOT NULL,
  PRIMARY KEY (window_end)
) ENGINE=InnoDB COMMENT='实时 GMV（1 分钟窗口，Flink 写入）';

CREATE TABLE IF NOT EXISTS rt_top_sku_5m (
  window_end  DATETIME     NOT NULL,
  sku_id      BIGINT       NOT NULL,
  category    VARCHAR(64)  NULL,
  order_cnt   BIGINT       NOT NULL,
  gmv         DECIMAL(16,2) NOT NULL,
  PRIMARY KEY (window_end, sku_id),
  KEY idx_cnt (window_end, order_cnt)
) ENGINE=InnoDB COMMENT='实时 SKU 热榜（5 分钟窗口，Flink 写入）';

-- ---------------------------------------------------------------------
-- 附：主从半同步检查（实验 E4 用，需在主库执行）
--   SHOW STATUS LIKE 'Rpl_semi_sync%';
--   从库：SHOW SLAVE STATUS\G  （关注 Seconds_Behind_Master / GTID）
-- ---------------------------------------------------------------------
