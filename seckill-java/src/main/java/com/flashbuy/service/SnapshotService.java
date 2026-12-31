package com.flashbuy.service;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 订单快照读取（MongoDB）。
 *
 * 为什么要单独超时：快照文档平均 3.6KB、P99 43KB，读的是大 value；
 * Mongo 一旦抖动，查询会拖住整个订单详情接口。这里用独立线程池 + 300ms 超时，
 * 超时立即降级为"只返回 MySQL 部分"，接口整体仍可用 —— 这是 E3 降级的读侧体现。
 */
@Service
public class SnapshotService {

    private static final Logger log = LoggerFactory.getLogger(SnapshotService.class);

    private final MongoTemplate mongo;

    @Value("${seckill.snapshot-timeout-ms:300}")
    private long timeoutMs;

    /** 专用线程池：与业务线程隔离，避免快照查询堆积把 Tomcat 线程吃光 */
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(
            8, 32, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2000),
            r -> {
                Thread t = new Thread(r, "snapshot-io");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    public SnapshotService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    /**
     * 按订单号取快照；超时或异常返回 empty，由调用方降级。
     */
    public Optional<Document> findByOrderNo(long orderNo) {
        CompletableFuture<Optional<Document>> future = CompletableFuture.supplyAsync(() -> {
            try {
                Document doc = mongo.findOne(
                        Query.query(Criteria.where("order_no").is(orderNo)), Document.class, "order_snapshot");
                return Optional.ofNullable(doc);
            } catch (Exception e) {
                log.warn("[SNAPSHOT_FAIL] orderNo={} 原因={}", orderNo, e.getMessage());
                return Optional.empty();
            }
        }, pool);

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[SNAPSHOT_TIMEOUT] orderNo={} 超过 {}ms，降级为只查 MySQL", orderNo, timeoutMs);
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 对账用：统计某一批订单号中，有多少在 Mongo 里没有快照 */
    public long countMissingSnapshot(java.util.List<Long> orderNos) {
        if (orderNos.isEmpty()) {
            return 0;
        }
        return orderNos.size() - findExisting(orderNos).size();
    }

    /**
     * 一次查询找出这批订单号里已存在的快照。
     * 逐条 exists 会变成 N 次往返（200 条就要 200 次），批量 $in 只需 1 次。
     */
    public java.util.Set<Long> findExisting(java.util.List<Long> orderNos) {
        java.util.Set<Long> hit = new java.util.HashSet<>();
        if (orderNos.isEmpty()) {
            return hit;
        }
        Query q = Query.query(Criteria.where("order_no").in(orderNos));
        q.fields().include("order_no").exclude("_id");
        for (Document d : mongo.find(q, Document.class, "order_snapshot")) {
            Object v = d.get("order_no");
            if (v instanceof Number n) {
                hit.add(n.longValue());
            }
        }
        return hit;
    }

    /** 批量插入重建的快照，一次网络往返 */
    public void insertBatch(java.util.List<Document> docs) {
        if (!docs.isEmpty()) {
            mongo.insert(docs, "order_snapshot");
            log.warn("[RECONCILE_REPAIR] 批量重建快照 {} 条", docs.size());
        }
    }

    /** 构建一条最小补偿快照（只含索引性字段，不伪造商品图文） */
    public Document buildRepairDoc(long orderNo, long userId, long activityId, String createTime, double amount) {
        return new Document()
                .append("order_no", orderNo)
                .append("user_id", userId)
                .append("activity_id", activityId)
                .append("create_time", createTime)
                .append("status", 1)
                .append("items", java.util.List.of())
                .append("payment", new Document("amount", amount))
                .append("ext", new Document("source", "repair"))
                .append("raw_text", "");
    }

    /** 是否存在该订单的快照 */
    public boolean exists(long orderNo) {
        return mongo.exists(Query.query(Criteria.where("order_no").is(orderNo)), "order_snapshot");
    }

}
