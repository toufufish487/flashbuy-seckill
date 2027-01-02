package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.flashbuy.entity.SeckillOrderMsg;

/**
 * 订单落库服务（消费端）。
 *
 * 幂等的三道保险：
 *   1) orders.order_no 是主键，重复消息插入直接冲突；
 *   2) order_idempotent.uk_req 唯一索引，锁定 requestId；
 *   3) 用 INSERT IGNORE，让重复消息静默跳过而不是抛异常打断整批。
 *
 * 这里选择"以数据库唯一索引为准"，而不是在内存里维护已处理集合 ——
 * 内存方案在服务重启或多实例部署时会失效，而唯一索引不会。
 */
@Service
public class OrderPersistService {

    private static final Logger log = LoggerFactory.getLogger(OrderPersistService.class);

    private static final String SQL_ORDER = """
            INSERT IGNORE INTO orders
              (order_no, user_id, activity_id, quantity, amount, status, payment_type, installments, create_time)
            VALUES (?, ?, ?, 1, ?, 1, 'credit_card', 1, ?)
            """;

    private static final String SQL_ITEM = """
            INSERT IGNORE INTO order_item
              (order_no, item_seq, sku_id, category, price, quantity, freight_value, seller_id)
            VALUES (?, 1, ?, ?, ?, 1, 0.00, ?)
            """;

    private static final String SQL_IDEMPOTENT = """
            INSERT IGNORE INTO order_idempotent
              (request_id, user_id, activity_id, sku_id, order_no, create_time)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;

    public OrderPersistService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 批量落库，返回实际新写入的订单数（重复消息不计入）。
     */
    public int persistBatch(List<SeckillOrderMsg> msgs) {
        if (msgs.isEmpty()) {
            return 0;
        }
        List<Object[]> orderArgs = new ArrayList<>(msgs.size());
        List<Object[]> itemArgs = new ArrayList<>(msgs.size());
        List<Object[]> idemArgs = new ArrayList<>(msgs.size());

        for (SeckillOrderMsg m : msgs) {
            Timestamp ts = new Timestamp(m.getCreateTime());
            orderArgs.add(new Object[]{m.getOrderNo(), m.getUserId(), m.getActivityId(), m.getAmount(), ts});
            itemArgs.add(new Object[]{m.getOrderNo(), m.getSkuId(), m.getCategory(), m.getPrice(), m.getSellerId()});
            idemArgs.add(new Object[]{m.getRequestId(), m.getUserId(), m.getActivityId(), m.getSkuId(),
                    m.getOrderNo(), ts});
        }

        int inserted = 0;
        // 三张表按顺序批量写入：主表 -> 明细 -> 幂等
        inserted = sumAffected(jdbc.batchUpdate(SQL_ORDER, orderArgs));
        jdbc.batchUpdate(SQL_ITEM, itemArgs);
        jdbc.batchUpdate(SQL_IDEMPOTENT, idemArgs);

        int duplicate = msgs.size() - inserted;
        if (duplicate > 0) {
            log.warn("[IDEMPOTENT] 本批 {} 条中有 {} 条是重复消息，已按幂等跳过", msgs.size(), duplicate);
        }
        return inserted;
    }

    private int sumAffected(int[] rows) {
        int s = 0;
        for (int r : rows) {
            if (r > 0) {
                s += r;
            }
        }
        return s;
    }

    /** 统计落库进度，供演示与对账使用 */
    public Map<String, Object> stats(long activityId) {
        Long orders = jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE activity_id = ?", Long.class, activityId);
        Long items = jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_item i JOIN orders o ON i.order_no = o.order_no WHERE o.activity_id = ?",
                Long.class, activityId);
        return Map.of("orders", orders == null ? 0 : orders, "items", items == null ? 0 : items);
    }
}
