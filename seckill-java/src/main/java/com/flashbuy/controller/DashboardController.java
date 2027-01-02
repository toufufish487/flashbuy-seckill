package com.flashbuy.controller;

import com.flashbuy.common.ApiResult;
import com.flashbuy.service.DashboardService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 运营大屏数据接口（M4）。
 * 前端 dashboard.html 每 3 秒轮询一次；只读聚合结果表，不碰订单主表。
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/realtime")
    public ApiResult<Map<String, Object>> realtime() {
        return ApiResult.ok(dashboardService.realtime());
    }
}
