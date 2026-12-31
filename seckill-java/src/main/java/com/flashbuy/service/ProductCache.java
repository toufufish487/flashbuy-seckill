package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 商品本地缓存。
 *
 * 为什么要它：秒杀主链路内不允许查 MySQL（一次点查 1~3ms，8000 QPS 直接打满连接池）。
 * 20 万商品约 20MB 内存，启动时一次性装载，之后主链路只读内存。
 */
@Component
public class ProductCache implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ProductCache.class);

    /** 商品精简信息：只保留下单与展示必需字段 */
    public record ProductInfo(long skuId, String title, String category,
                              double price, String sellerId, int weightG) {
    }

    private final JdbcTemplate jdbc;
    private final Map<Long, ProductInfo> cache = new ConcurrentHashMap<>(300_000);

    public ProductCache(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        long t0 = System.currentTimeMillis();
        try {
            jdbc.query("SELECT sku_id, title, category, price, seller_id, weight_g FROM product",
                    rs -> {
                        ProductInfo p = new ProductInfo(
                                rs.getLong("sku_id"),
                                rs.getString("title"),
                                rs.getString("category"),
                                rs.getDouble("price"),
                                rs.getString("seller_id"),
                                rs.getInt("weight_g"));
                        cache.put(p.skuId(), p);
                    });
            log.info("商品缓存装载完成：{} 条，耗时 {} ms", cache.size(), System.currentTimeMillis() - t0);
        } catch (Exception e) {
            // 商品表还没导入时不应阻止服务启动，降级为懒加载
            log.warn("商品缓存装载失败（可能数据尚未导入）：{}", e.getMessage());
        }
    }

    /**
     * 取商品信息；缓存未命中时回查一次数据库并写回缓存。
     */
    public ProductInfo get(long skuId) {
        ProductInfo p = cache.get(skuId);
        if (p != null) {
            return p;
        }
        try {
            p = jdbc.queryForObject(
                    "SELECT sku_id, title, category, price, seller_id, weight_g FROM product WHERE sku_id = ?",
                    (rs, i) -> new ProductInfo(
                            rs.getLong("sku_id"),
                            rs.getString("title"),
                            rs.getString("category"),
                            rs.getDouble("price"),
                            rs.getString("seller_id"),
                            rs.getInt("weight_g")),
                    skuId);
        } catch (Exception e) {
            return null;
        }
        if (p != null) {
            cache.put(skuId, p);
        }
        return p;
    }

    public int size() {
        return cache.size();
    }
}
