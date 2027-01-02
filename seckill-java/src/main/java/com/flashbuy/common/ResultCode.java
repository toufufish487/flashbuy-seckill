package com.flashbuy.common;

/**
 * 业务返回码。
 * 与 docs/契约 中的 code 一一对应，前端按 code 决定提示文案，不解析 msg。
 */
public enum ResultCode {
    SUCCESS(0, "ok"),
    SOLD_OUT(1001, "已售罄"),
    DUPLICATE(1002, "重复下单"),
    LIMITED(1003, "该商品限购一件"),
    RATE_LIMITED(1004, "当前请求过多，请稍后重试"),
    NOT_WARMED(1005, "活动库存未预热"),
    ORDER_NOT_FOUND(1006, "订单不存在"),
    DEGRADED(2001, "系统繁忙，请稍后再试"),
    MQ_SEND_FAIL(2002, "下单排队失败，请重试"),
    SYSTEM_ERROR(5000, "系统异常");

    private final int code;
    private final String msg;

    ResultCode(int code, String msg) {
        this.code = code;
        this.msg = msg;
    }

    public int getCode() {
        return code;
    }

    public String getMsg() {
        return msg;
    }
}
