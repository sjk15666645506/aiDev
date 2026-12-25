package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.*;

@Service
public class MeiliSearchService {

    private static final Logger log = LoggerFactory.getLogger(MeiliSearchService.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String meiliBaseUrl;

    /** 构造 MeiliSearchService
     * @param restTemplate  HTTP 客户端
     * @param objectMapper  JSON 序列化/反序列化
     * @param host          Meilisearch 主机地址（${meilisearch.host}）
     * @param port          Meilisearch 端口号（${meilisearch.port}） */
    public MeiliSearchService(RestTemplate restTemplate,
                              ObjectMapper objectMapper,
                              @Value("${meilisearch.host}") String host,
                              @Value("${meilisearch.port}") int port) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.meiliBaseUrl = "http://" + host + ":" + port;
    }

    /**
     * BM25 全文搜索 Meilisearch 索引。
     *
     * @param index  索引名称（对应 collection 名）
     * @param query  搜索关键词
     * @param limit  返回条数
     * @return 与 VectorService.parseSearchResults 相同结构的结果列表
     */
    public List<Map<String, Object>> search(String index, String query, int limit) {
        try {
            String url = meiliBaseUrl + "/indexes/" + index + "/search";

            Map<String, Object> body = new HashMap<>();
            body.put("q", query);
            body.put("limit", limit);
            body.put("attributesToRetrieve", new String[]{
                    "id", "text", "file_path", "file_name", "chunk_index",
                    "location", "file_type", "file_hash"
            });

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

            long start = System.currentTimeMillis();
            ResponseEntity<JsonNode> response = restTemplate.postForEntity(url, entity, JsonNode.class);
            long elapsed = System.currentTimeMillis() - start;

            List<Map<String, Object>> results = parseHits(response.getBody());
            log.info("Meilisearch[{}] 搜索完成: 关键词={}, 结果数={}, 耗时={}ms",
                    index, StringUtils.truncate(query, 30), results.size(), elapsed);
            return results;
        } catch (Exception e) {
            log.warn("Meilisearch 搜索失败(非致命): {} — {}",
                    StringUtils.truncate(query, 30), e.getMessage());
            return Collections.emptyList();
        }
    }

    /** 增量写入文档（按 id 覆盖更新）；失败记录日志不阻断主流程
     * @param index 索引名称
     * @param docs  文档列表（含 id 及其他字段） */
    public void addDocuments(String index, List<Map<String, Object>> docs) {
        if (docs == null || docs.isEmpty()) return;
        String url = meiliBaseUrl + "/indexes/" + index + "/documents";
        postIndexWrite(index, url, docs, "增量写入", docs.size());
    }

    /** 按文档 id 批量删除；失败记录日志不阻断主流程
     * @param index 索引名称
     * @param ids   待删除文档 id 列表 */
    public void deleteDocuments(String index, List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        String url = meiliBaseUrl + "/indexes/" + index + "/documents/delete-batch";
        postIndexWrite(index, url, ids, "批量删除", ids.size());
    }

    private void postIndexWrite(String index, String url, Object payload, String action, int count) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            restTemplate.postForEntity(url, new HttpEntity<>(payload, headers), JsonNode.class);
            log.info("Meilisearch[{}] {}完成: count={}", index, action, count);
        } catch (Exception e) {
            log.error("Meilisearch[{}] {}失败(不会自动重发，可通过重建索引修复): count={} — {}",
                    index, action, count, e.getMessage());
        }
    }

    /** 解析 Meilisearch 响应，将 hits 转为统一格式（与 VectorService 兼容） */
    private List<Map<String, Object>> parseHits(JsonNode responseBody) {
        List<Map<String, Object>> results = new ArrayList<>();
        JsonNode hits = responseBody.path("hits");
        int rank = 1;
        for (JsonNode hit : hits) {
            Map<String, Object> item = new HashMap<>();
            item.put("id", hit.path("id").asText());
            // Meilisearch 不返回 score，用排名位置的倒数作为近似分
            item.put("score", 1.0 / (rank + 1));
            String text = hit.path("text").asText("");
            if (!text.isEmpty()) item.put("text", text);
            String filePath = hit.path("file_path").asText("");
            if (!filePath.isEmpty()) item.put("file_path", filePath);
            String fileName = hit.path("file_name").asText("");
            if (!fileName.isEmpty()) item.put("file_name", fileName);
            if (hit.has("chunk_index")) item.put("chunk_index", hit.get("chunk_index").asInt());
            String location = hit.path("location").asText("");
            if (!location.isEmpty()) item.put("location", location);
            if (hit.has("file_type")) item.put("file_type", hit.get("file_type").asText());
            results.add(item);
            rank++;
        }
        return results;
    }
}
