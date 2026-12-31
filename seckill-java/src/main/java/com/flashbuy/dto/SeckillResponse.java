package com.flashbuy.dto;

/**
 * 下单返回体：只返回订单号与状态，不返回价格等明细。
 * 因为此时订单尚未落库，价格由消费端补齐，接口必须保持轻量（P99 < 50ms）。
 */
public class SeckillResponse {

    private long orderNo;
    private String status;

    public SeckillResponse() {
    }

    public SeckillResponse(long orderNo, String status) {
        this.orderNo = orderNo;
        this.status = status;
    }

    public long getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(long orderNo) {
        this.orderNo = orderNo;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }
}
