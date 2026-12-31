package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import com.flashbuy.common.RedisKeys;

import java.util.List;

/**
 * 秒杀库存服务：Redis Lua 原子扣减。
 *
 * 设计要点：
 *   - 去重、限购、扣库存三步必须在一次 EVAL 内完成，任何拆分成多次网络往返的方案都会超卖；
 *   - 脚本加载后走 EVALSHA，避免每次传输脚本正文；
 *   - 失败路径不做任何写入，因此无需补偿（只有下单成功但 MQ 发送失败才需要回补）。
 */
@Service
public class SeckillRedisService {

    private static final Logger log = LoggerFactory.getLogger(SeckillRedisService.class);

    /** 扣减结果 */
    public enum DeductResult {
        SUCCESS, SOLD_OUT, LIMITED, DUPLICATE, NOT_WARMED;

        public static DeductResult from(long code) {
            return switch ((int) code) {
                case 1 -> SUCCESS;
                case -1 -> SOLD_OUT;
                case -2 -> LIMITED;
                case -3 -> DUPLICATE;
                case -4 -> NOT_WARMED;
                default -> throw new IllegalStateException("未知的 Lua 返回码: " + code);
            };
        }
    }

    private final StringRedisTemplate redis;
    private final RedisScript<Long> script;

    /** 限购标记存活时长：覆盖整场活动，活动结束后自然过期 */
    private final long limitTtlMinutes;

    /** 去重标记存活时长 */
    private final long dedupTtlSeconds;

    public SeckillRedisService(StringRedisTemplate redis,
                               @Value("${seckill.limit-ttl-minutes:1440}") long limitTtlMinutes,
                               @Value("${seckill.dedup-ttl-seconds:300}") long dedupTtlSeconds) {
        this.redis = redis;
        this.limitTtlMinutes = limitTtlMinutes;
        this.dedupTtlSeconds = dedupTtlSeconds;
        // 脚本从 classpath 加载，避免把大段 Lua 硬编码进 Java
        DefaultRedisScript<Long> s = new DefaultRedisScript<>();
        s.setLocation(new ClassPathResource("scripts/seckill.lua"));
        s.setResultType(Long.class);
        this.script = s;
    }

    /**
     * 原子扣减：去重 → 限购 → 扣库存，三步在一次 Lua 执行内完成。
     */
    public DeductResult deduct(long activityId, long skuId, long userId, String requestId) {
        List<String> keys = List.of(
                RedisKeys.stock(activityId, skuId),
                RedisKeys.userLimit(activityId, skuId, userId),
                RedisKeys.request(requestId));
        Long code = redis.execute(script, keys,
                String.valueOf(limitTtlMinutes * 60_000),
                String.valueOf(dedupTtlSeconds * 1000));
        if (code == null) {
            throw new IllegalStateException("Lua 脚本返回 null，Redis 可能未就绪");
        }
        DeductResult result = DeductResult.from(code);
        if (result != DeductResult.SUCCESS) {
            log.debug("扣减失败 activity={} sku={} user={} 原因={}", activityId, skuId, userId, result);
        }
        return result;
    }

    /**
     * 预热：把 MySQL 里的活动库存写入 Redis。
     * 活动开始前必须调用，否则 Lua 会返回 NOT_WARMED。
     */
    public void warmUp(long activityId, long skuId, int stock) {
        redis.opsForValue().set(RedisKeys.stock(activityId, skuId), String.valueOf(stock));
    }

    /**
     * 回补：下单成功但消息发送失败时，把库存与限购/去重标记一并还原。
     * 顺序上必须先还原库存再删标记，否则并发下会被别的请求抢走刚回补的名额。
     */
    public void restore(long activityId, long skuId, long userId, String requestId) {
        String stockKey = RedisKeys.stock(activityId, skuId);
        Long remain = redis.opsForValue().increment(stockKey);
        redis.delete(List.of(
                RedisKeys.userLimit(activityId, skuId, userId),
                RedisKeys.request(requestId)));
        log.warn("[RESTORE] 回补库存 activity={} sku={} user={} 回补后={}", activityId, skuId, userId, remain);
    }

    /** 读取当前剩余库存，仅用于演示与对账 */
    public int getStock(long activityId, long skuId) {
        String v = redis.opsForValue().get(RedisKeys.stock(activityId, skuId));
        return v == null ? -1 : Integer.parseInt(v);
    }

    /** 清空某个活动的所有 key，供压测前重置现场 */
    public long reset(long activityId, java.util.Collection<Long> skuIds) {
        long deleted = 0;
        // 只清理本场次涉及的 SKU，避免遍历 20 万商品
        for (Long sku : skuIds) {
            Boolean b = redis.delete(RedisKeys.stock(activityId, sku));
            if (Boolean.TRUE.equals(b)) {
                deleted++;
            }
        }
        deleted += scanAndDelete("seckill:user:" + activityId + ":*");
        deleted += scanAndDelete("seckill:req:*");
        return deleted;
    }

    private long scanAndDelete(String pattern) {
        // 演示环境 key 总量约 1 万，直接用 KEYS 同步清理即可；
        // 若后续要上生产，应改为 SCAN 游标分批删除，避免阻塞 Redis 主线程。
        java.util.Set<String> keys = redis.keys(pattern);
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        Long n = redis.delete(keys);
        return n == null ? 0 : n;
    }
}
