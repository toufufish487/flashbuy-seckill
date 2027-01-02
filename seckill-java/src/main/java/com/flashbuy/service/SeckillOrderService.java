package com.flashbuy.service;

import com.flashbuy.common.ApiResult;
import com.flashbuy.common.OrderNoGenerator;
import com.flashbuy.common.ResultCode;
import com.flashbuy.dto.SeckillRequest;
import com.flashbuy.dto.SeckillResponse;
import com.flashbuy.entity.SeckillOrderMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 秒杀下单编排（M1 核心链路）。
 *
 * 链路：降级判断 → Redis Lua 原子扣减 → 生成单调 orderNo → 投递 Kafka → 立即返回 QUEUED
 * 全程不碰 MySQL：这是接口能做到 P99 数十毫秒的根本原因。
 */
@Service
public class SeckillOrderService {

    private static final Logger log = LoggerFactory.getLogger(SeckillOrderService.class);

    private final SeckillRedisService redisService;
    private final OrderMessageProducer producer;
    private final ProductCache productCache;
    private final DegradeSwitch degrade;
    private final OrderNoGenerator orderNoGenerator = new OrderNoGenerator();

    public SeckillOrderService(SeckillRedisService redisService,
                               OrderMessageProducer producer,
                               ProductCache productCache,
                               DegradeSwitch degrade) {
        this.redisService = redisService;
        this.producer = producer;
        this.productCache = productCache;
        this.degrade = degrade;
    }

    public ApiResult<SeckillResponse> seckill(SeckillRequest req) {
        if (!req.valid()) {
            return ApiResult.fail(ResultCode.SYSTEM_ERROR, "请求参数不完整");
        }

        // 1) Redis 不可用时快速失败，绝不打到 MySQL（否则秒杀流量会直接冲垮订单库）
        if (degrade.is(DegradeSwitch.Mode.REDIS_DOWN)) {
            return ApiResult.fail(ResultCode.DEGRADED);
        }

        // 2) 原子扣减：去重 + 限购 + 扣库存
        SeckillRedisService.DeductResult r = redisService.deduct(
                req.getActivityId(), req.getSkuId(), req.getUserId(), req.getRequestId());

        if (r != SeckillRedisService.DeductResult.SUCCESS) {
            return switch (r) {
                case SOLD_OUT -> ApiResult.fail(ResultCode.SOLD_OUT);
                case LIMITED -> ApiResult.fail(ResultCode.LIMITED);
                case DUPLICATE -> ApiResult.fail(ResultCode.DUPLICATE);
                case NOT_WARMED -> ApiResult.fail(ResultCode.NOT_WARMED);
                default -> ApiResult.fail(ResultCode.SYSTEM_ERROR);
            };
        }

        // 3) 生成单调订单号（此时库存已扣，后续任何失败都必须回补）
        long orderNo = orderNoGenerator.next();

        ProductCache.ProductInfo p = productCache.get(req.getSkuId());
        if (p == null) {
            redisService.restore(req.getActivityId(), req.getSkuId(), req.getUserId(), req.getRequestId());
            log.error("[ORDER_FAIL] 商品不存在 sku={}，已回补库存", req.getSkuId());
            return ApiResult.fail(ResultCode.SYSTEM_ERROR, "商品不存在");
        }

        long now = System.currentTimeMillis();
        SeckillOrderMsg msg = new SeckillOrderMsg();
        msg.setOrderNo(orderNo);
        msg.setRequestId(req.getRequestId());
        msg.setUserId(req.getUserId());
        msg.setActivityId(req.getActivityId());
        msg.setSkuId(req.getSkuId());
        msg.setSkuTitle(p.title());
        msg.setCategory(p.category());
        msg.setPrice(p.price());
        // 秒杀价按 8 折计入实付，便于演示"活动价与日常价的差异"
        msg.setAmount(Math.round(p.price() * 0.8 * 100) / 100.0);
        msg.setSellerId(p.sellerId());
        msg.setCreateTime(now);
        msg.setTs(now);

        // 4) 投递 Kafka；失败必须回补，否则会出现"库存扣了但订单不存在"
        if (!producer.send(msg)) {
            redisService.restore(req.getActivityId(), req.getSkuId(), req.getUserId(), req.getRequestId());
            return ApiResult.fail(ResultCode.MQ_SEND_FAIL);
        }

        return ApiResult.ok(new SeckillResponse(orderNo, "QUEUED"));
    }
}
