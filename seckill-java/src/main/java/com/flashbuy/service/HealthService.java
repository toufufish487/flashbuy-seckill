package com.flashbuy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 中间件健康探测。
 * 每个依赖独立 try-catch：任一不可用只标 DOWN，不影响接口返回 200，
 * 否则压测/演练时整个健康检查会变成 500，反而掩盖真实状态。
 */
@Service
public class HealthService {

    private static final Logger log = LoggerFactory.getLogger(HealthService.class);

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> kafka;
    private final org.springframework.data.mongodb.core.MongoTemplate mongo;

    @org.springframework.beans.factory.annotation.Value("${elasticsearch.url:http://127.0.0.1:9200}")
    private String esUrl;

    public HealthService(JdbcTemplate jdbc, StringRedisTemplate redis,
                         KafkaTemplate<String, String> kafka,
                         org.springframework.data.mongodb.core.MongoTemplate mongo) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.kafka = kafka;
        this.mongo = mongo;
    }

    public Map<String, String> check() {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("mysql", probe(() -> jdbc.queryForObject("SELECT 1", Integer.class) != null));
        result.put("redis", probe(() -> {
            String pong = redis.getConnectionFactory().getConnection().ping();
            return "PONG".equalsIgnoreCase(pong);
        }));
        result.put("kafka", probe(() -> {
            kafka.partitionsFor("seckill-order");
            return true;
        }));
        result.put("mongodb", probe(() -> {
            mongo.executeCommand("{ ping: 1 }");
            return true;
        }));
        result.put("elasticsearch", probe(() -> {
            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(2)).build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest
                    .newBuilder(java.net.URI.create(esUrl + "/_cluster/health"))
                    .timeout(java.time.Duration.ofSeconds(2)).GET().build();
            java.net.http.HttpResponse<String> resp = http.send(req,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        }));
        return result;
    }

    private String probe(Probe p) {
        try {
            return p.run() ? "UP" : "DOWN";
        } catch (Exception e) {
            log.debug("健康探测失败：{}", e.getMessage());
            return "DOWN";
        }
    }

    @FunctionalInterface
    private interface Probe {
        boolean run() throws Exception;
    }
}
