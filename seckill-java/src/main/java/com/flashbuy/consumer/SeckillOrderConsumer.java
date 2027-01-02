package com.flashbuy.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import com.flashbuy.entity.SeckillOrderMsg;
import com.flashbuy.service.OrderMessageProducer;
import com.flashbuy.service.OrderPersistService;

import java.util.ArrayList;
import java.util.List;

/**
 * 秒杀订单消费者：把 Kafka 里的订单批量落进 MySQL。
 *
 * 三个关键设计：
 *   1) 批量消费（max-poll-records=50）+ 批量 insert：单条 insert 8000 QPS 撑不住，
 *      批量后同样的行数只需几十次网络往返，这是削峰后能追平流入的前提。
 *   2) 手动提交位点：只有落库成功才 ack，避免"提交了位点但数据没写进去"导致丢单。
 *   3) 单条解析失败只丢该条到死信，不能让整批回滚 —— 否则一条脏消息会卡死整个分区。
 */
@Component
public class SeckillOrderConsumer {

    private static final Logger log = LoggerFactory.getLogger(SeckillOrderConsumer.class);

    private final OrderPersistService persistService;
    private final OrderMessageProducer producer;
    private final ObjectMapper mapper;

    public SeckillOrderConsumer(OrderPersistService persistService,
                                OrderMessageProducer producer,
                                ObjectMapper mapper) {
        this.persistService = persistService;
        this.producer = producer;
        this.mapper = mapper;
    }

    @KafkaListener(topics = OrderMessageProducer.TOPIC_ORDER)
    public void onBatch(List<ConsumerRecord<String, String>> records, Acknowledgment ack) {
        long t0 = System.currentTimeMillis();
        List<SeckillOrderMsg> msgs = new ArrayList<>(records.size());

        for (ConsumerRecord<String, String> rec : records) {
            try {
                msgs.add(mapper.readValue(rec.value(), SeckillOrderMsg.class));
            } catch (Exception e) {
                producer.sendToDlq(rec.value(), "反序列化失败: " + e.getMessage());
            }
        }

        try {
            int inserted = persistService.persistBatch(msgs);
            ack.acknowledge();
            log.info("[CONSUME] 批次 {} 条，新增 {} 条，耗时 {} ms",
                    records.size(), inserted, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            // 落库抛异常时不 ack，位点未提交，重平衡/重启后会重新消费这批消息，
            // 配合 INSERT IGNORE 保证重复消费不会产生脏数据。
            log.error("[CONSUME_FAIL] 批量落库失败，本批 {} 条未提交位点：{}", msgs.size(), e.getMessage(), e);
        }
    }
}
