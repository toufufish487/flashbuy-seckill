package com.flashbuy.service;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 运营大屏数据聚合（M4）。
 *
 * 数据来源分工（刻意不让大屏直查订单主表）：
 *   实时：MySQL rt_gmv_1m / rt_top_sku_5m —— 由 Flink SQL 1 分钟/5 分钟窗口写入；
 *   T+1 ：MySQL ads_gmv_report / ads_funnel —— 由 Spark 数仓回写；
 *   预测：Redis ml:hot:sku —— 由 LightGBM 离线训练后写入（热度预测闭环）。
 *
 * 降级策略：Flink 挂掉时 rt_* 表不再增长，接口照常返回但标记 stale=true，
 * 大屏上显示"数据已停更 N 秒"，而不是白屏或 500。
 */
@Service
public class DashboardService {

    /** 超过这个秒数没有新窗口，就认为流计算链路停了 */
    private static final long STALE_SECONDS = 180;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public DashboardService(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    public Map<String, Object> realtime() {
        Map<String, Object> out = new LinkedHashMap<>();

        // 1) 最近 30 个分钟窗口的 GMV / 单量（大屏折线图）
        List<Map<String, Object>> series = jdbc.queryForList(
                "SELECT window_end, gmv, paid_orders FROM rt_gmv_1m " +
                "ORDER BY window_end DESC LIMIT 30");
        series.sort((a, b) -> String.valueOf(a.get("window_end")).compareTo(String.valueOf(b.get("window_end"))));
        out.put("series", series);

        // 2) 最新一个窗口的汇总（大屏大数字）
        Map<String, Object> latest = series.isEmpty() ? Map.of()
                : series.get(series.size() - 1);
        out.put("latest", latest);

        // 3) 最近 5 分钟窗口内 SKU 热榜 Top10
        out.put("topSku", jdbc.queryForList(
                "SELECT sku_id, category, order_cnt, gmv, window_end FROM rt_top_sku_5m " +
                "WHERE window_end = (SELECT MAX(window_end) FROM rt_top_sku_5m) " +
                "ORDER BY order_cnt DESC LIMIT 10"));

        // 4) 近 7 天 T+1 报表（数仓回写，验证"离线/实时对得上"）
        out.put("daily", jdbc.queryForList(
                "SELECT dt, gmv, paid_orders FROM ads_gmv_report ORDER BY dt DESC LIMIT 7"));

        // 5) 预测热度榜（Redis ZSET，离线模型产出）
        out.put("hotPredicted", predictedHotSkus(10));

        // 6) 数据新鲜度：Flink 是否还在出数
        Long ageSeconds = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, MAX(window_end), NOW()) FROM rt_gmv_1m", Long.class);
        long age = ageSeconds == null ? -1 : ageSeconds;
        out.put("staleAfterSeconds", STALE_SECONDS);
        out.put("dataAgeSeconds", age);
        out.put("stale", age < 0 || age > STALE_SECONDS);
        out.put("serverTime", LocalDateTime.now().withNano(0).toString());
        return out;
    }

    /** 从 Redis 读 LightGBM 预测的最热 SKU（含预测值），用于"预热命中"演示 */
    private List<Map<String, Object>> predictedHotSkus(int topN) {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> skus = redis.opsForZSet().reverseRange("ml:hot:sku", 0, topN - 1);
        if (skus == null) {
            return list;
        }
        for (String sku : skus) {
            Map<Object, Object> detail = redis.opsForHash().entries("ml:pred:" + sku);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("skuId", Long.parseLong(sku));
            row.put("score", redis.opsForZSet().score("ml:hot:sku", sku));
            row.put("category", detail.getOrDefault("category", "-"));
            row.put("predictPaid", detail.getOrDefault("pred_next_paid", "-"));
            row.put("viewCnt", detail.getOrDefault("view_cnt", "-"));
            list.add(row);
        }
        return list;
    }
}
