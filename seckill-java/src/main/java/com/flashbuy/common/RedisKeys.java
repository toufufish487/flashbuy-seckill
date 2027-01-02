package com.flashbuy.common;

/**
 * Redis key 规范（与 docs/契约 第三份契约保持一致）。
 * 集中在这里定义，避免各处用字符串拼接出现拼写不一致。
 */
public final class RedisKeys {

    private RedisKeys() {
    }

    /** 活动库存：Lua 原子扣减的对象 */
    public static String stock(long activityId, long skuId) {
        return "seckill:stock:" + activityId + ":" + skuId;
    }

    /** 用户限购标记 */
    public static String userLimit(long activityId, long skuId, long userId) {
        return "seckill:user:" + activityId + ":" + skuId + ":" + userId;
    }

    /** 请求去重 */
    public static String request(String requestId) {
        return "seckill:req:" + requestId;
    }

}
