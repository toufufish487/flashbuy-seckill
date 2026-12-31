package com.flashbuy.entity;

/**
 * Kafka 消息体：seckill-order topic 的 value。
 *
 * 为什么把商品价格/类目/卖家一起带上：
 *   消费端落库需要写 order_item，如果每条消息都回查一次 MySQL 商品表，
 *   8000 QPS 下会变成 8000 次点查。生产端从本地商品缓存取出随消息携带，
 *   消费端就只做纯写入，这是"削峰 + 批量落库"能跑出高吞吐的前提。
 */
public class SeckillOrderMsg {

    private long orderNo;
    private String requestId;
    private long userId;
    private long activityId;
    private long skuId;
    private String skuTitle;
    private String category;
    private double price;
    private double amount;
    private String sellerId;
    private long createTime;
    private long ts;

    public long getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(long orderNo) {
        this.orderNo = orderNo;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public long getActivityId() {
        return activityId;
    }

    public void setActivityId(long activityId) {
        this.activityId = activityId;
    }

    public long getSkuId() {
        return skuId;
    }

    public void setSkuId(long skuId) {
        this.skuId = skuId;
    }

    public String getSkuTitle() {
        return skuTitle;
    }

    public void setSkuTitle(String skuTitle) {
        this.skuTitle = skuTitle;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public double getPrice() {
        return price;
    }

    public void setPrice(double price) {
        this.price = price;
    }

    public double getAmount() {
        return amount;
    }

    public void setAmount(double amount) {
        this.amount = amount;
    }

    public String getSellerId() {
        return sellerId;
    }

    public void setSellerId(String sellerId) {
        this.sellerId = sellerId;
    }

    public long getCreateTime() {
        return createTime;
    }

    public void setCreateTime(long createTime) {
        this.createTime = createTime;
    }

    public long getTs() {
        return ts;
    }

    public void setTs(long ts) {
        this.ts = ts;
    }
}
