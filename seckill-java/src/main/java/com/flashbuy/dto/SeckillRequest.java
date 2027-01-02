package com.flashbuy.dto;

/**
 * 秒杀下单请求体。
 * requestId 由前端生成（UUID），用于网络重试场景下的幂等去重。
 */
public class SeckillRequest {

    private String requestId;
    private Long userId;
    private Long activityId;
    private Long skuId;

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getActivityId() {
        return activityId;
    }

    public void setActivityId(Long activityId) {
        this.activityId = activityId;
    }

    public Long getSkuId() {
        return skuId;
    }

    public void setSkuId(Long skuId) {
        this.skuId = skuId;
    }

    /** 基础校验：缺任何一个字段都无法继续，直接拒绝而不是抛空指针 */
    public boolean valid() {
        return requestId != null && !requestId.isBlank()
                && userId != null && userId > 0
                && activityId != null && activityId > 0
                && skuId != null && skuId > 0;
    }
}
