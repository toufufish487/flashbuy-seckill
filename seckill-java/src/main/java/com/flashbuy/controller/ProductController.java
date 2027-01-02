package com.flashbuy.controller;

import com.flashbuy.common.ApiResult;
import com.flashbuy.service.ProductSearchService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商品检索（M2）：关键词 + 类目 + 价格区间。
 * 走 Redis 缓存 -> Elasticsearch 倒排索引，不查 MySQL 全表。
 */
@RestController
@RequestMapping("/api/product")
public class ProductController {

    private final ProductSearchService searchService;
    private final JdbcTemplate jdbc;

    public ProductController(ProductSearchService searchService, JdbcTemplate jdbc) {
        this.searchService = searchService;
        this.jdbc = jdbc;
    }

    @GetMapping("/search")
    public ApiResult<Map<String, Object>> search(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Double minPrice,
            @RequestParam(required = false) Double maxPrice,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ApiResult.ok(searchService.search(keyword, category, minPrice, maxPrice, page, Math.min(size, 50)));
    }

    /**
     * 商品详情（按 SKU 主键直查，用于秒杀页的商品卡）。
     * 走的是 InnoDB 主键，属于毫秒级点查，不需要走 ES。
     */
    @GetMapping("/detail")
    public ApiResult<Map<String, Object>> detail(@RequestParam long skuId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sku_id, title, category, price, seller_id FROM product WHERE sku_id = ?", skuId);
        if (rows.isEmpty()) {
            return ApiResult.ok(new LinkedHashMap<>());
        }
        Map<String, Object> row = new LinkedHashMap<>(rows.get(0));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("skuId", row.get("sku_id"));
        out.put("title", row.get("title"));
        out.put("category", row.get("category"));
        out.put("price", row.get("price"));
        out.put("sellerId", row.get("seller_id"));
        return ApiResult.ok(out);
    }
}
