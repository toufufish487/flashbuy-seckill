#!/bin/bash
# =====================================================================
# Kafka topic 初始化（在任一 broker 容器内执行，或宿主机装了 kafka 客户端也可）
# 用法：docker exec -it kafka-1 bash /ddl/kafka_topics.sh
# 说明：
#   seckill-order   12 分区：分区数决定消费并行度；key=sku_id 保证同 SKU 有序
#   user-behavior   12 分区：行为日志，供 Flink / HDFS 两路消费
#   seckill-alert    6 分区：Flink 异常流量告警
#   rf=3 + min.insync.replicas=2：配合生产者 acks=all，kill 一个 broker 不丢消息
#   （E4 Raft 选举实验依赖这个配置来证明"0 丢失"）
# =====================================================================
set -e
BS=localhost:9092

kafka-topics.sh --bootstrap-server $BS --create --if-not-exists \
  --topic seckill-order --partitions 12 --replication-factor 3 \
  --config min.insync.replicas=2 --config retention.ms=604800000

kafka-topics.sh --bootstrap-server $BS --create --if-not-exists \
  --topic user-behavior --partitions 12 --replication-factor 3 \
  --config min.insync.replicas=2 --config retention.ms=604800000

kafka-topics.sh --bootstrap-server $BS --create --if-not-exists \
  --topic seckill-alert --partitions 6 --replication-factor 3 \
  --config min.insync.replicas=2

kafka-topics.sh --bootstrap-server $BS --describe --topic seckill-order
