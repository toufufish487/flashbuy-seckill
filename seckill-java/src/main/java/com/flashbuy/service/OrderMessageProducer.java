package com.flashbuy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.flashbuy.entity.SeckillOrderMsg;

import java.util.concurrent.TimeUnit;

/**
 * 订单消息生产者。
 *
 * 关键约束：
 *   - key 必须用 skuId，保证同一 SKU 的消息落同一个分区、被顺序消费；
 *   - acks=all（见 application.yml），配合消费端幂等，做到"不丢单"；
 *   - 同步等待发送结果（最多 3 秒），失败要能不吞掉这个事实，因为调用方需要回补库存。
 */
@Service
public class OrderMessageProducer {

    private static final Logger log = LoggerFactory.getLogger(OrderMessageProducer.class);
    public static final String TOPIC_ORDER = "seckill-order";
    public static final String TOPIC_DLQ = "seckill-order-dlq";

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;

    public OrderMessageProducer(KafkaTemplate<String, String> kafka, ObjectMapper mapper) {
        this.kafka = kafka;
        this.mapper = mapper;
    }

    /**
     * @return true 表示消息已被 broker 确认；false 表示发送失败，调用方必须回补库存
     */
    public boolean send(SeckillOrderMsg msg) {
        try {
            String payload = mapper.writeValueAsString(msg);
            kafka.send(TOPIC_ORDER, String.valueOf(msg.getSkuId()), payload)
                    .get(3, TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            log.error("[MQ_FAIL] 订单消息发送失败 orderNo={} sku={} 原因={}",
                    msg.getOrderNo(), msg.getSkuId(), e.getMessage());
            return false;
        }
    }

    /** 消费失败的消息投到死信队列，供对账任务与人工排查 */
    public void sendToDlq(String payload, String reason) {
        try {
            kafka.send(TOPIC_DLQ, payload);
            log.warn("[DLQ] 已投递死信 reason={}", reason);
        } catch (Exception e) {
            log.error("[DLQ_FAIL] 死信投递失败：{}", e.getMessage());
        }
    }
}
