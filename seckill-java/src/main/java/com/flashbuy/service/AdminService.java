package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运维操作：库存预热、现场重置、状态汇总。
 * 全部通过 HTTP 暴露，方便压测脚本与答辩现场一键调用。
 */
@Service
public class AdminService {

    private static final Logger log = LoggerFactory.getLogger(AdminService.class);

    private final JdbcTemplate jdbc;
    private final SeckillRedisService redisService;
    private final OrderPersistService persistService;

    public AdminService(JdbcTemplate jdbc, SeckillRedisService redisService, OrderPersistService persistService) {
        this.jdbc = jdbc;
        this.redisService = redisService;
        this.persistService = persistService;
    }

    /** 读取活动 SKU 列表 */
    public List<Map<String, Object>> activityItems(long activityId) {
        return jdbc.queryForList(
                "SELECT sku_id, stock FROM seckill_item WHERE activity_id = ? ORDER BY sku_id", activityId);
    }

    /**
     * 预热：把 MySQL 里的活动库存灌进 Redis。
     * @return 预热的 SKU 数量与总库存
     */
    public Map<String, Object> warmUp(long activityId) {
        List<Map<String, Object>> items = activityItems(activityId);
        int total = 0;
        for (Map<String, Object> it : items) {
            long skuId = ((Number) it.get("sku_id")).longValue();
            int stock = ((Number) it.get("stock")).intValue();
            redisService.warmUp(activityId, skuId, stock);
            total += stock;
        }
        log.info("[WARMUP] 活动 {} 预热 {} 个 SKU，总库存 {}", activityId, items.size(), total);
        return Map.of("activityId", activityId, "skuCount", items.size(), "totalStock", total);
    }

    /** 重置现场：清空该活动的 Redis 库存/限购/去重 key，可选清掉本场已落库订单 */
    public Map<String, Object> reset(long activityId, boolean dropOrders) {
        List<Map<String, Object>> items = activityItems(activityId);
        List<Long> skus = items.stream()
                .map(it -> ((Number) it.get("sku_id")).longValue())
                .toList();
        long deletedKeys = redisService.reset(activityId, skus);

        int deletedOrders = 0;
        if (dropOrders) {
            // 先删明细再删主表，避免留下孤儿行
            jdbc.update("DELETE i FROM order_item i JOIN orders o ON i.order_no = o.order_no WHERE o.activity_id = ?",
                    activityId);
            deletedOrders = jdbc.update("DELETE FROM orders WHERE activity_id = ?", activityId);
            jdbc.update("DELETE FROM order_idempotent WHERE activity_id = ?", activityId);
        }
        log.warn("[RESET] 活动 {} 清理 Redis key {} 个，订单 {} 条", activityId, deletedKeys, deletedOrders);
        return Map.of("activityId", activityId, "deletedKeys", deletedKeys, "deletedOrders", deletedOrders);
    }

    /**
     * 现场状态汇总：用于演示时"一眼看出超卖没有"。
     * 核心等式：预置总库存 - MySQL 已落库订单数 == Redis 剩余库存
     */
    public Map<String, Object> stats(long activityId) {
        List<Map<String, Object>> items = activityItems(activityId);
        long presetStock = items.stream().mapToLong(it -> ((Number) it.get("stock")).longValue()).sum();

        long redisRemain = 0;
        long soldOutSku = 0;
        for (Map<String, Object> it : items) {
            long skuId = ((Number) it.get("sku_id")).longValue();
            int s = redisService.getStock(activityId, skuId);
            if (s < 0) {
                // -1 表示未预热
                continue;
            }
            redisRemain += s;
            if (s == 0) {
                soldOutSku++;
            }
        }

        Map<String, Object> db = persistService.stats(activityId);
        long dbOrders = ((Number) db.get("orders")).longValue();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activityId", activityId);
        result.put("skuCount", items.size());
        result.put("presetStock", presetStock);
        result.put("redisRemain", redisRemain);
        result.put("mysqlOrders", dbOrders);
        result.put("soldOutSku", soldOutSku);
        // 一致性判断：Redis 剩余 + 已落库订单 应当等于预置库存
        result.put("consistent", presetStock - dbOrders == redisRemain);
        result.put("diff", presetStock - dbOrders - redisRemain);
        return result;
    }
}
