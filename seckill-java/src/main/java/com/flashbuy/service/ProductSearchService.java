package com.flashbuy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 商品检索（M2）：Redis 缓存 -> Elasticsearch 倒排检索 -> 拼装结果。
 *
 * 为什么不用 MySQL LIKE：%关键词% 无法走索引，20 万商品全表扫要几百毫秒；
 * ES 的倒排索引把这一步压到毫秒级，这是 M2 "多维检索"能成立的前提。
 *
 * 缓存策略：同一个查询串缓存 60 秒，且缓存空结果（防穿透）。
 */
@Service
public class ProductSearchService {

    private static final Logger log = LoggerFactory.getLogger(ProductSearchService.class);
    private static final String CACHE_PREFIX = "seckill:cache:search:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    @Value("${elasticsearch.url:http://127.0.0.1:9200}")
    private String esUrl;

    public ProductSearchService(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /**
     * 多维检索：关键词 + 类目 + 价格区间。
     */
    public Map<String, Object> search(String keyword, String category,
                                      Double minPrice, Double maxPrice, int page, int size) {
        String cacheKey = CACHE_PREFIX + Math.abs((keyword + "|" + category + "|" + minPrice + "|" + maxPrice
                + "|" + page + "|" + size).hashCode());
        String cached = redis.opsForValue().get(cacheKey);
        if (cached != null) {
            try {
                Map<String, Object> m = mapper.readValue(cached, Map.class);
                m.put("cached", true);
                return m;
            } catch (Exception ignored) {
                // 缓存损坏就当作未命中，继续走 ES
            }
        }

        Map<String, Object> result = queryEs(keyword, category, minPrice, maxPrice, page, size);
        try {
            // 命中为空也缓存，TTL 短一些，防止空查询反复穿透到 ES
            long ttl = ((Number) result.getOrDefault("total", 0)).longValue() == 0 ? 10 : 60;
            redis.opsForValue().set(cacheKey, mapper.writeValueAsString(result), ttl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[CACHE_FAIL] {}", e.getMessage());
        }
        result.put("cached", false);
        return result;
    }

    private Map<String, Object> queryEs(String keyword, String category,
                                        Double minPrice, Double maxPrice, int page, int size) {
        List<Object> must = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            must.add(Map.of("multi_match", Map.of(
                    "query", keyword,
                    "fields", List.of("title^2", "category"))));
        }
        List<Object> filter = new ArrayList<>();
        if (category != null && !category.isBlank()) {
            // category 是 text + keyword 双类型：精确过滤必须走 keyword 子字段
            filter.add(Map.of("term", Map.of("category.keyword", category)));
        }
        if (minPrice != null || maxPrice != null) {
            Map<String, Object> range = new LinkedHashMap<>();
            if (minPrice != null) {
                range.put("gte", minPrice);
            }
            if (maxPrice != null) {
                range.put("lte", maxPrice);
            }
            filter.add(Map.of("range", Map.of("price", range)));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", (page - 1) * size);
        body.put("size", size);
        body.put("query", Map.of("bool", Map.of("must", must, "filter", filter)));
        body.put("sort", List.of(Map.of("_score", "desc"), Map.of("sku_id", "asc")));
        // 默认 total 最多统计到 10000，宽泛关键词会显示成 10000；显式要求精确总数
        body.put("track_total_hits", true);

        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String json = mapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create(esUrl + "/product/_search"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = mapper.readTree(resp.body());
            JsonNode hits = root.path("hits");

            List<Map<String, Object>> list = new ArrayList<>();
            for (JsonNode h : hits.path("hits")) {
                Map<String, Object> item = new LinkedHashMap<>(mapper.convertValue(h.path("_source"), Map.class));
                item.put("score", h.path("_score").asDouble());
                list.add(item);
            }
            out.put("total", hits.path("total").path("value").asLong());
            out.put("page", page);
            out.put("size", size);
            out.put("items", list);
        } catch (Exception e) {
            log.error("[ES_FAIL] 检索失败：{}", e.getMessage());
            // ES 不可用时返回空结果而不是 500，前端仍能渲染空态
            out.put("total", 0);
            out.put("items", List.of());
            out.put("degraded", true);
            out.put("error", e.getMessage());
        }
        return out;
    }
}
