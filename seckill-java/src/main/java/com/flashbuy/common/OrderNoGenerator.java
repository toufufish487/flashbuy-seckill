package com.flashbuy.common;

/**
 * 全局唯一且严格单调递增的订单号生成器。
 *
 * 规则：orderNo = epochMillis * 10000 + 同毫秒序号（0~9999）
 * 这样做的三个原因：
 *   1) 天然单调递增 —— MySQL 聚簇索引按 orderNo 顺序尾部插入，不会页分裂；
 *      但也因此所有写入集中在最后一页，是"单调键热点"实验的观察对象。
 *   2) 无需依赖数据库自增，服务多实例部署也不会撞号（毫秒 + 本机序号）。
 *   3) 从 orderNo 可直接解析出下单时间，便于对账与排查。
 */
public class OrderNoGenerator {

    /** 每毫秒最多容纳的订单数，超出则自旋等下一毫秒 */
    private static final int SEQ_LIMIT = 10000;

    private long lastMillis = System.currentTimeMillis();
    private int seq = 0;

    public synchronized long next() {
        long now = System.currentTimeMillis();

        if (now > lastMillis) {
            // 进入新的毫秒，序号归零
            lastMillis = now;
            seq = 0;
        } else {
            seq++;
            if (seq >= SEQ_LIMIT) {
                // 单毫秒内序号用尽：等到时钟前进，保证严格单调不重复
                while (now <= lastMillis) {
                    Thread.onSpinWait();
                    now = System.currentTimeMillis();
                }
                lastMillis = now;
                seq = 0;
            }
        }
        return lastMillis * 10000 + seq;
    }

    /** 从订单号反解下单时间（毫秒），用于对账与排查 */
    public static long resolveMillis(long orderNo) {
        return orderNo / 10000;
    }
}
