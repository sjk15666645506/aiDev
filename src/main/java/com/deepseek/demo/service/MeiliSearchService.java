package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
public class MeiliSearchService {
    private static final Logger log = LoggerFactory.getLogger(MeiliSearchService.class);
    private static final Set<String> FAILED_TASK_STATUSES = Set.of("failed", "canceled");
    private final RestTemplate restTemplate;
    private final String meiliBaseUrl;

    public MeiliSearchService(RestTemplate restTemplate,
                             @Value("${meilisearch.host}") String host, @Value("${meilisearch.port}") int port) {
        this.restTemplate = restTemplate;
        this.meiliBaseUrl = "http://" + host + ":" + port;
    }

    public List<Map<String, Object>> search(String index, String query, int limit, String filter) {
        Map<String, Object> body = new HashMap<>();
        body.put("q", query);
        body.put("limit", limit);
        body.put("attributesToRetrieve", new String[]{"id", "text", "file_path", "file_name", "chunk_index",
                "location", "file_type", "file_hash", "batch_id"});
        if (filter != null) body.put("filter", filter);
        JsonNode response = this.post("/indexes/" + index + "/search", body);
        List<Map<String, Object>> results = new ArrayList<>();
        int rank = 1;
        for (JsonNode hit : response.path("hits")) {
            Map<String, Object> item = new HashMap<>();
            item.put("id", hit.path("id").asText());
            item.put("score", 1.0 / (rank++ + 1));
            for (String key : new String[]{"text", "file_path", "file_name", "location", "file_type", "file_hash", "batch_id"}) {
                if (hit.has(key)) item.put(key, hit.get(key).asText());
            }
            if (hit.has("chunk_index")) item.put("chunk_index", hit.get("chunk_index").asInt());
            results.add(item);
        }
        log.info("全文检索完成: index={}, query={}, count={}", index, StringUtils.truncate(query, 50), results.size());
        return results;
    }

    public void ensureIndex(String index) {
        try {
            restTemplate.getForObject(meiliBaseUrl + "/indexes/" + index, JsonNode.class);
        } catch (HttpClientErrorException.NotFound e) {
            this.awaitTask(this.post("/indexes", Map.of("uid", index, "primaryKey", "id")));
        }
        JsonNode settings = restTemplate.getForObject(meiliBaseUrl + "/indexes/" + index + "/settings/filterable-attributes", JsonNode.class);
        Set<String> attributes = new LinkedHashSet<>();
        if (settings != null) settings.forEach(a -> attributes.add(a.asText()));
        if (attributes.contains("batch_id") && attributes.contains("file_path")) return;
        attributes.add("batch_id");
        attributes.add("file_path");
        this.awaitTask(restTemplate.exchange(meiliBaseUrl + "/indexes/" + index + "/settings/filterable-attributes",
                HttpMethod.PUT, this.entity(attributes), JsonNode.class).getBody());
    }

    public void addDocuments(String index, List<Map<String, Object>> docs) {
        if (docs.isEmpty()) return;
        this.awaitTask(this.post("/indexes/" + index + "/documents", docs));
        log.info("全文索引写入确认: index={}, count={}", index, docs.size());
    }

    public void rebuild(String index, List<Map<String, Object>> docs) {
        String temporary = index + "-rebuild-" + UUID.randomUUID();
        this.ensureIndex(index);
        this.ensureIndex(temporary);
        this.addDocuments(temporary, docs);
        this.awaitTask(this.post("/swap-indexes", List.of(Map.of("indexes", List.of(index, temporary)))));
        this.awaitTask(restTemplate.exchange(meiliBaseUrl + "/indexes/" + temporary, HttpMethod.DELETE, null, JsonNode.class).getBody());
        log.info("全文索引重建完成: index={}, count={}", index, docs.size());
    }

    public void deleteDocuments(String index, List<String> ids) {
        if (ids.isEmpty()) return;
        this.awaitTask(this.post("/indexes/" + index + "/documents/delete-batch", ids));
        log.info("全文索引删除确认: index={}, count={}", index, ids.size());
    }

    private HttpEntity<Object> entity(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    private JsonNode post(String path, Object body) {
        return restTemplate.postForObject(meiliBaseUrl + path, this.entity(body), JsonNode.class);
    }

    private void awaitTask(JsonNode accepted) {
        if (accepted == null || !accepted.has("taskUid")) throw new IllegalStateException("全文索引未返回任务编号");
        int id = accepted.get("taskUid").asInt();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            JsonNode task = restTemplate.getForObject(meiliBaseUrl + "/tasks/" + id, JsonNode.class);
            String status = task == null ? "" : task.path("status").asText();
            if ("succeeded".equals(status)) return;
            if (FAILED_TASK_STATUSES.contains(status)) {
                log.error("全文索引任务失败: task={}, result={}", id, task);
                throw new IllegalStateException("全文索引任务失败");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("全文索引任务被中断", e);
            }
        }
        throw new IllegalStateException("全文索引任务确认超时");
    }
}
