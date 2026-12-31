package com.flashbuy.controller;

import com.flashbuy.common.ApiResult;
import com.flashbuy.common.ResultCode;
import com.flashbuy.service.SnapshotService;
import org.bson.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 订单查询（M3 读侧）：MySQL 主表与明细 + MongoDB 商品快照，两库拼装返回。
 *
 * 快照查询带 300ms 超时（见 SnapshotService），超时时 snapshotAvailable=false，
 * 接口仍然返回 MySQL 部分 —— 单库故障不能让整个查询挂掉。
 */
@RestController
@RequestMapping("/api/order")
public class OrderQueryController {

    private final JdbcTemplate jdbc;
    private final SnapshotService snapshotService;

    public OrderQueryController(JdbcTemplate jdbc, SnapshotService snapshotService) {
        this.jdbc = jdbc;
        this.snapshotService = snapshotService;
    }

    @GetMapping("/{orderNo}")
    public ApiResult<Map<String, Object>> detail(@PathVariable long orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT order_no, user_id, activity_id, quantity, amount, status, payment_type, installments, create_time "
                        + "FROM orders WHERE order_no = ?", orderNo);
        if (rows.isEmpty()) {
            return ApiResult.fail(ResultCode.ORDER_NOT_FOUND);
        }
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT item_seq, sku_id, category, price, quantity, freight_value, seller_id "
                        + "FROM order_item WHERE order_no = ? ORDER BY item_seq", orderNo);

        Map<String, Object> result = new LinkedHashMap<>();
        result.putAll(rows.get(0));
        result.put("items", items);

        // 并行查 Mongo 快照，带超时降级
        long t0 = System.currentTimeMillis();
        Optional<Document> snap = snapshotService.findByOrderNo(orderNo);
        result.put("snapshotAvailable", snap.isPresent());
        result.put("snapshotCostMs", System.currentTimeMillis() - t0);
        snap.ifPresent(doc -> result.put("snapshot", doc));
        return ApiResult.ok(result);
    }

    /** 快照文档结构预览：演示 Mongo 里存的"变长嵌套 + 大 value"到底长什么样 */
    @GetMapping("/{orderNo}/snapshot")
    public ApiResult<Map<String, Object>> snapshot(@PathVariable long orderNo) {
        Optional<Document> snap = snapshotService.findByOrderNo(orderNo);
        if (snap.isEmpty()) {
            return ApiResult.fail(ResultCode.ORDER_NOT_FOUND, "快照不存在或查询超时");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("snapshot", snap.get());
        out.put("rawTextLength", String.valueOf(snap.get().get("raw_text")).length());
        return ApiResult.ok(out);
    }
}
