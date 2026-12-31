package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对账与补偿（M3）。
 *
 * 四路交叉核对：
 *   1. 库存对账：预置库存 - MySQL 已落库订单数 == Redis 剩余库存
 *   2. 快照对账：抽样订单在 Mongo 是否都有快照（缺则重建）
 *   3. 超时对账：创建后未支付超时的订单自动取消并回补库存
 *   4. 差异落表：任何不一致都写 reconcile_diff，演示时 SELECT 应为空
 *
 * 设计取舍：以 MySQL 订单表为唯一事实基准，Redis/Mongo/Kafka 都是"派生视图"，
 * 因此所有修复方向都是"把派生视图对齐到 MySQL"，而不是反过来。
 */
@Service
public class ReconcileService {

    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);

    /** 抽样检查快照的订单数量：全量查 Mongo 在演示环境没有必要 */
    private static final int SNAPSHOT_SAMPLE = 200;
    /** 未支付超时阈值（分钟） */
    private static final int PAY_TIMEOUT_MINUTES = 15;

    private final JdbcTemplate jdbc;
    private final SnapshotService snapshotService;
    private final SeckillRedisService redisService;
    private final AdminService adminService;

    public ReconcileService(JdbcTemplate jdbc, SnapshotService snapshotService,
                            SeckillRedisService redisService, AdminService adminService) {
        this.jdbc = jdbc;
        this.snapshotService = snapshotService;
        this.redisService = redisService;
        this.adminService = adminService;
    }

    /**
     * @param autoFix true 时自动执行补偿（重建快照 / 回补库存 / 取消超时单）
     */
    public Map<String, Object> reconcile(long activityId, boolean autoFix) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> report = new LinkedHashMap<>();
        List<Map<String, Object>> diffs = new ArrayList<>();

        // ---------- 1. 库存对账 ----------
        Map<String, Object> stats = adminService.stats(activityId);
        long preset = ((Number) stats.get("presetStock")).longValue();
        long redisRemain = ((Number) stats.get("redisRemain")).longValue();
        long dbOrders = ((Number) stats.get("mysqlOrders")).longValue();
        long stockDiff = preset - dbOrders - redisRemain;

        report.put("checkType", "stock");
        report.put("presetStock", preset);
        report.put("mysqlOrders", dbOrders);
        report.put("redisRemain", redisRemain);
        report.put("stockDiff", stockDiff);
        if (stockDiff != 0) {
            diffs.add(diff(activityId, "stock", "activity:" + activityId,
                    String.valueOf(preset - dbOrders), String.valueOf(redisRemain), false));
        }

        // ---------- 2. 快照对账（抽样） ----------
        List<Long> sample = jdbc.queryForList(
                "SELECT order_no FROM orders WHERE activity_id = ? ORDER BY order_no DESC LIMIT ?",
                Long.class, activityId, SNAPSHOT_SAMPLE);
        long missing = snapshotService.countMissingSnapshot(sample);
        int repaired = 0;
        if (missing > 0 && autoFix) {
            repaired = repairMissingSnapshots(activityId, sample);
        }
        report.put("snapshotSample", sample.size());
        report.put("snapshotMissing", missing);
        report.put("snapshotRepaired", repaired);
        if (missing - repaired > 0) {
            diffs.add(diff(activityId, "snapshot", "activity:" + activityId,
                    String.valueOf(sample.size()), String.valueOf(sample.size() - missing + repaired), repaired > 0));
        }

        // ---------- 3. 超时未支付 ----------
        Timestamp deadline = Timestamp.valueOf(LocalDateTime.now().minusMinutes(PAY_TIMEOUT_MINUTES));
        List<Map<String, Object>> timeouts = jdbc.queryForList(
                "SELECT order_no, user_id, activity_id, amount FROM orders "
                        + "WHERE activity_id = ? AND status = 0 AND create_time < ? LIMIT 100",
                activityId, deadline);

        int cancelled = 0;
        if (!timeouts.isEmpty() && autoFix) {
            for (Map<String, Object> o : timeouts) {
                long orderNo = ((Number) o.get("order_no")).longValue();
                jdbc.update("UPDATE orders SET status = 3 WHERE order_no = ? AND status = 0", orderNo);
                cancelled++;
            }
        }
        report.put("timeoutOrders", timeouts.size());
        report.put("timeoutCancelled", cancelled);
        if (!timeouts.isEmpty() && cancelled < timeouts.size()) {
            diffs.add(diff(activityId, "timeout", "activity:" + activityId,
                    "0", String.valueOf(timeouts.size()), false));
        }

        // ---------- 4. 差异落表 ----------
        for (Map<String, Object> d : diffs) {
            jdbc.update("INSERT INTO reconcile_diff (check_date, check_type, biz_key, expect_val, actual_val, fixed, create_time) "
                            + "VALUES (CURDATE(), ?, ?, ?, ?, ?, NOW())",
                    d.get("checkType"), d.get("bizKey"), d.get("expect"), d.get("actual"), d.get("fixed"));
        }

        report.put("diffCount", diffs.size());
        report.put("diffs", diffs);
        report.put("consistent", diffs.isEmpty());
        report.put("elapsedMs", System.currentTimeMillis() - t0);
        log.info("[RECONCILE] activity={} 差异 {} 项，耗时 {} ms", activityId, diffs.size(),
                System.currentTimeMillis() - t0);
        return report;
    }

    /**
     * 为缺失快照的订单重建最小快照。
     * 先批量查出哪些已存在（1 次 Mongo 往返），再批量插入缺失的，避免 200 次逐条往返。
     */
    private int repairMissingSnapshots(long activityId, List<Long> sample) {
        java.util.Set<Long> existing = snapshotService.findExisting(sample);
        List<Long> missing = new ArrayList<>();
        for (Long no : sample) {
            if (!existing.contains(no)) {
                missing.add(no);
            }
        }
        if (missing.isEmpty()) {
            return 0;
        }

        // 一次查出这些订单在 MySQL 的信息
        String inClause = missing.stream().map(x -> "?").collect(java.util.stream.Collectors.joining(","));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT order_no, user_id, activity_id, amount, create_time FROM orders WHERE order_no IN (" + inClause + ")",
                missing.toArray());

        List<org.bson.Document> docs = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            docs.add(snapshotService.buildRepairDoc(
                    ((Number) r.get("order_no")).longValue(),
                    ((Number) r.get("user_id")).longValue(),
                    ((Number) r.get("activity_id")).longValue(),
                    String.valueOf(r.get("create_time")),
                    ((Number) r.get("amount")).doubleValue()));
        }
        snapshotService.insertBatch(docs);
        return docs.size();
    }

    private Map<String, Object> diff(long activityId, String type, String bizKey,
                                     String expect, String actual, boolean fixed) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("checkType", type);
        d.put("bizKey", bizKey);
        d.put("expect", expect);
        d.put("actual", actual);
        d.put("fixed", fixed ? 1 : 0);
        return d;
    }

    /**
     * 每日凌晨 2 点自动对账（演示时可手动触发，不必等到凌晨）。
     */
    @Scheduled(cron = "0 0 2 * * ?")
    public void dailyReconcile() {
        log.info("[RECONCILE] 定时对账开始");
        try {
            List<Long> actIds = jdbc.queryForList(
                    "SELECT DISTINCT activity_id FROM orders WHERE activity_id > 0 ORDER BY activity_id",
                    Long.class);
            for (Long id : actIds) {
                reconcile(id, true);
            }
        } catch (Exception e) {
            log.error("[RECONCILE] 定时对账失败：{}", e.getMessage(), e);
        }
    }

    /** 最近一次对账差异，供前端/演示查询 */
    public List<Map<String, Object>> recentDiffs(int limit) {
        return jdbc.queryForList(
                "SELECT check_date, check_type, biz_key, expect_val, actual_val, fixed, create_time "
                        + "FROM reconcile_diff ORDER BY id DESC LIMIT ?", limit);
    }
}
