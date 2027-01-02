package com.flashbuy.controller;

import com.flashbuy.common.ApiResult;
import com.flashbuy.dto.SeckillRequest;
import com.flashbuy.dto.SeckillResponse;
import com.flashbuy.service.SeckillOrderService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 秒杀下单接口（M1）。
 */
@RestController
@RequestMapping("/api/seckill")
public class SeckillController {

    private final SeckillOrderService seckillOrderService;

    public SeckillController(SeckillOrderService seckillOrderService) {
        this.seckillOrderService = seckillOrderService;
    }

    /**
     * POST /api/seckill/order
     * 成功返回 {code:0, data:{orderNo, status:"QUEUED"}}，不代表订单已落库，
     * 落库由 Kafka 消费端异步完成（最终一致）。
     */
    @PostMapping("/order")
    public ApiResult<SeckillResponse> order(@RequestBody SeckillRequest req) {
        return seckillOrderService.seckill(req);
    }
}
