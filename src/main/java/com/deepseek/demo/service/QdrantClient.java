package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.PostConstruct;
import java.util.*;
import java.util.function.Consumer;

@Component
public class QdrantClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantClient.class);

    private final RestTemplate restTemplate;
    private final QdrantEmbeddingStore embeddingStore;
    private final String qdrantHost;
    private final int qdrantPort;
    private final int qdrantGrpcPort;
    private final String docCollection;
    /** 向量维度，与当前 Embedding 模型输出一致（bge-m3=1024，nomic-embed-text=768） */
    private final int embedDim;

    private String docVectorName;

    public QdrantClient(RestTemplate restTemplate,
                        @Value("${qdrant.host}") String qdrantHost,
                        @Value("${qdrant.port}") int qdrantPort,
                        @Value("${qdrant.grpc-port}") int qdrantGrpcPort,
                        @Value("${qdrant.doc-collection}") String docCollection,
                        @Value("${ollama.embed-dim:768}") int embedDim) {
        this.restTemplate = restTemplate;
        this.qdrantHost = qdrantHost;
        this.qdrantPort = qdrantPort;
        this.qdrantGrpcPort = qdrantGrpcPort;
        this.docCollection = docCollection;
        this.embedDim = embedDim;
        this.embeddingStore = QdrantEmbeddingStore.builder()
                .host(qdrantHost)
                .port(qdrantGrpcPort)
                .collectionName(docCollection)
                .build();
        log.info("QdrantEmbeddingStore 已创建: host={}, grpcPort={}, collection={}",
                qdrantHost, qdrantGrpcPort, docCollection);
    }

    @PostConstruct
    public void init() {
        try {
            docVectorName = detectVectorName(docCollection);
            if (docVectorName == null) {
                createCollection(docCollection);
            }
            log.info("QdrantClient 初始化完成: doc={}(vector={})", docCollection, docVectorName);
            new Thread(this::repairCollectionVectors,
                    "qdrant-vector-repair").start();
        } catch (Exception e) {
            log.warn("QdrantClient 初始化失败，将在首次搜索时重试: {}", e.getMessage());
        }
    }

    // ── URL helpers ──

    public String qdrantUrl(String path) {
        return "http://" + qdrantHost + ":" + qdrantPort + path;
    }

    private HttpEntity<Object> jsonEntity(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    private JsonNode postJson(String url, Object body) {
        return restTemplate.postForEntity(url, jsonEntity(body), JsonNode.class).getBody();
    }

    private JsonNode exchangeJson(String url, HttpMethod method, Object body) {
        return restTemplate.exchange(url, method, jsonEntity(body), JsonNode.class).getBody();
    }

    private void putJson(String url, Object body) {
        restTemplate.put(url, jsonEntity(body));
    }

    // ── Collection management ──

    public void createCollection(String collection) {
        String url = qdrantUrl("/collections/" + collection);
        Map<String, Object> vectorsConfig = new HashMap<>();
        vectorsConfig.put("size", embedDim);
        vectorsConfig.put("distance", "Cosine");
        Map<String, Object> body = new HashMap<>();
        body.put("vectors", vectorsConfig);

        try {
            exchangeJson(url, HttpMethod.PUT, body);
            log.info("Collection 创建成功: {}", collection);
        } catch (HttpClientErrorException e) {
            if (e.getRawStatusCode() == 409) {
                log.info("Collection 已存在，跳过创建: {}", collection);
            } else {
                throw e;
            }
        }
    }

    public String detectVectorName(String collection) {
        String url = qdrantUrl("/collections/" + collection);
        try {
            ResponseEntity<JsonNode> resp = restTemplate.getForEntity(url, JsonNode.class);
            JsonNode vectors = resp.getBody().path("result").path("config").path("params").path("vectors");
            if (vectors.isObject() && vectors.has("size")) {
                return null;
            }
            Iterator<String> it = vectors.fieldNames();
            if (it.hasNext()) return it.next();
        } catch (Exception ignored) {
        }
        return null;
    }

    // ── Search (REST API) ──

    public List<Map<String, Object>> search(String collection, float[] vector, int limit, String vectorName,
                                            Map<String, Object> filter) {
        String url = qdrantUrl("/collections/" + collection + "/points/search");

        Map<String, Object> body = new HashMap<>();
        body.put("vector", toSearchVectorParam(vector, vectorName));
        body.put("limit", limit);
        body.put("with_payload", true);
        body.put("with_vector", false);
        body.put("filter", filter);

        try {
            JsonNode result = postJson(url, body).path("result");

            List<Map<String, Object>> results = new ArrayList<>();
            if (result.isArray()) {
                for (JsonNode point : result) {
                    Map<String, Object> item = new HashMap<>();
                    JsonNode id = point.get("id");
                    item.put("id", id != null ? id.asText() : UUID.randomUUID().toString());
                    item.put("score", point.path("score").asDouble(0.0));

                    JsonNode payload = point.path("payload");
                    item.put("text", extractPayloadField(payload, "text", "content"));
                    String filePath = extractPayloadField(payload, "file_path", "filePath");
                    if (filePath != null) item.put("file_path", filePath);
                    String fileName = extractPayloadField(payload, "file_name", "fileName");
                    if (fileName != null) item.put("file_name", fileName);
                    if (payload.has("chunk_index")) item.put("chunk_index", payload.get("chunk_index").asInt(0));
                    if (payload.has("total_chunks")) item.put("total_chunks", payload.get("total_chunks").asInt(0));
                    String location = extractPayloadField(payload, "location");
                    if (location != null && !location.isEmpty()) item.put("location", location);

                    results.add(item);
                }
            }
            return results;
        } catch (HttpClientErrorException e) {
            log.error("REST API 搜索失败({}): {}", e.getRawStatusCode(), e.getMessage());
            throw e;
        }
    }

    // ── Vector repair ──

    public void repairCollectionVectors() {
        String scrollUrl = qdrantUrl("/collections/" + docCollection + "/points/scroll");

        int expectedDim = embedDim;
        int totalRemoved = 0;

        try {
            JsonNode nextOffset = null;
            while (true) {
                Map<String, Object> body = new HashMap<>();
                body.put("limit", 100);
                body.put("with_payload", false);
                body.put("with_vector", true);
                if (nextOffset != null) body.put("offset", nextOffset);

                JsonNode responseBody = postJson(scrollUrl, body);
                JsonNode points = responseBody.path("result").path("points");
                if (!points.isArray() || points.size() == 0) break;

                List<String> badIds = new ArrayList<>();
                for (JsonNode p : points) {
                    if (countVectorDimensions(p.path("vector")) != expectedDim) {
                        badIds.add(p.path("id").asText());
                    }
                }

                if (!badIds.isEmpty()) {
                    log.warn("发现 {} 个异常向量点(维度≠{})，准备清理", badIds.size(), expectedDim);
                    deletePoints(docCollection, badIds);
                    totalRemoved += badIds.size();
                }

                nextOffset = responseBody.path("result").path("next_page_offset");
                if (nextOffset.isMissingNode() || nextOffset.isNull()) break;
            }
        } catch (Exception e) {
            log.warn("向量修复过程异常: {}", e.getMessage());
        }

        if (totalRemoved > 0) {
            log.warn("向量修复完成，共移除 {} 个异常点(维度≠{})", totalRemoved, expectedDim);
        }
    }

    private int countVectorDimensions(JsonNode vectorNode) {
        if (vectorNode == null || vectorNode.isNull()) return 0;
        if (vectorNode.isArray()) return vectorNode.size();
        if (vectorNode.isObject()) {
            int max = 0;
            for (JsonNode v : vectorNode) {
                if (v.isArray() && v.size() > max) max = v.size();
            }
            return max;
        }
        return 0;
    }

    private void deletePoints(String collection, List<String> pointIds) {
        String url = qdrantUrl("/collections/" + collection + "/points/delete");
        Map<String, Object> body = new HashMap<>();
        body.put("points", pointIds);

        postJson(url, body);
        log.info("已删除 {} 个异常点", pointIds.size());
    }

    // ── Delete by file (filter) ──

    /** 按 file_path 过滤分页获取该文档全部分片 id，供增量清理 Meilisearch 使用
     * @param fileId 文档 ID（payload.file_path）
     * @return 分片 id 列表 */
    public List<String> scrollIdsByFileId(String fileId) {
        String url = qdrantUrl("/collections/" + docCollection + "/points/scroll");
        List<String> ids = new ArrayList<>();
        Map<String, Object> baseBody = new HashMap<>();
        baseBody.put("filter", pathMatchFilter(fileId));
        baseBody.put("limit", 256);
        baseBody.put("with_payload", false);
        baseBody.put("with_vectors", false);

        try {
            scrollAllPoints(url, baseBody, pt -> ids.add(pt.path("id").asText()));
        } catch (Exception e) {
            throw new IllegalStateException("查询文档分片失败", e);
        }
        return ids;
    }

    private Map<String, Object> pathMatchFilter(String fileId) {
        Map<String, Object> match = new HashMap<>();
        match.put("key", "file_path");
        Map<String, Object> value = new HashMap<>();
        value.put("value", fileId);
        match.put("match", value);
        Map<String, Object> filter = new HashMap<>();
        filter.put("must", Collections.singletonList(match));
        return filter;
    }

    private void scrollAllPoints(String url, Map<String, Object> baseBody,
                                 Consumer<JsonNode> pointConsumer) throws Exception {
        JsonNode nextOffset = null;
        while (true) {
            Map<String, Object> body = new HashMap<>(baseBody);
            if (nextOffset != null) body.put("offset", nextOffset);
            JsonNode resp = postJson(url, body).path("result");
            JsonNode points = resp.path("points");
            if (!points.isArray() || points.size() == 0) break;
            points.forEach(pointConsumer);
            nextOffset = resp.path("next_page_offset");
            if (nextOffset.isMissingNode() || nextOffset.isNull()) break;
        }
    }

    // ── Upsert (HTTP — QdrantEmbeddingStore 不支持自定义 ID + payload) ──

    public void upsertBatch(List<Map<String, Object>> points) {
        putJson(qdrantUrl("/collections/" + docCollection + "/points?wait=true"), Map.of("points", points));
        log.info("向量批次写入完成: collection={}, count={}", docCollection, points.size());
    }

    public void deleteDocPoints(List<String> ids) {
        if (ids.isEmpty()) return;
        postJson(qdrantUrl("/collections/" + docCollection + "/points/delete?wait=true"), Map.of("points", ids));
        log.info("向量分片清理完成: collection={}, count={}", docCollection, ids.size());
    }

    public List<Map<String, Object>> allDocuments() {
        List<Map<String, Object>> result = new ArrayList<>();
        try {
            scrollAllPoints(qdrantUrl("/collections/" + docCollection + "/points/scroll"),
                    Map.of("limit", 256, "with_payload", true, "with_vectors", false), pt -> {
                        Map<String, Object> doc = new HashMap<>();
                        doc.put("id", pt.path("id").asText());
                        pt.path("payload").fields().forEachRemaining(e -> {
                            if (e.getValue().isIntegralNumber()) doc.put(e.getKey(), e.getValue().asInt());
                            else doc.put(e.getKey(), e.getValue().asText());
                        });
                        result.add(doc);
                    });
        } catch (Exception e) {
            throw new IllegalStateException("读取向量索引失败", e);
        }
        return result;
    }

    public String scrollWithRange(String collection, String filePath, int startIdx, int endIdx,
                                  Map<String, Object> visibility) {
        List<Object> indices = new ArrayList<>();
        for (String key : new String[]{"chunk_index", "chunkIndex"}) {
            indices.add(Map.of("key", key, "range", Map.of("gte", startIdx, "lte", endIdx)));
        }
        Map<String, Object> filter = Map.of("must", List.of(
                Map.of("should", buildFileMatchShould(filePath)), Map.of("should", indices), visibility));
        List<JsonNode> points = new ArrayList<>();
        try {
            scrollAllPoints(qdrantUrl("/collections/" + collection + "/points/scroll"),
                    Map.of("filter", filter, "limit", 100, "with_payload", true), points::add);
        } catch (Exception e) {
            throw new IllegalStateException("上下文读取失败", e);
        }
        return sortAndAssemble(points);
    }

    private List<Object> buildFileMatchShould(String filePath) {
        List<Object> fileMatchOr = new ArrayList<>();
        for (String key : new String[]{"file_path", "filePath"}) {
            Map<String, Object> mc = new HashMap<>();
            mc.put("key", key);
            Map<String, String> mv = new HashMap<>();
            mv.put("value", filePath);
            mc.put("match", mv);
            fileMatchOr.add(mc);
        }
        return fileMatchOr;
    }

    private String sortAndAssemble(List<JsonNode> points) {
        if (points.isEmpty()) return null;

        points.sort(Comparator.comparingInt(p -> {
            JsonNode pl = p.path("payload");
            return pl.has("chunk_index") ? pl.get("chunk_index").asInt(0)
                    : pl.has("chunkIndex") ? pl.get("chunkIndex").asInt(0) : 0;
        }));

        StringBuilder full = new StringBuilder();
        for (JsonNode p : points) {
            String text = extractPayloadField(p.path("payload"), "text", "content");
            if (text != null) full.append(text).append('\n');
        }
        return full.toString().strip();
    }

    // ── Payload parsing ──

    public String extractPayloadField(JsonNode payload, String... keys) {
        for (String key : keys) {
            if (payload.has(key)) {
                return payload.get(key).asText();
            }
        }
        return null;
    }

    // ── Vector params ──

    public Object toVectorParam(float[] vector, String vectorName) {
        if (vectorName != null) {
            return Collections.singletonMap(vectorName, toList(vector));
        }
        return toList(vector);
    }

    public Object toSearchVectorParam(float[] vector, String vectorName) {
        if (vectorName == null) return toList(vector);
        Map<String, Object> named = new HashMap<>();
        named.put("name", vectorName);
        named.put("vector", toList(vector));
        return named;
    }

    public List<Double> toList(float[] arr) {
        List<Double> list = new ArrayList<>(arr.length);
        for (float v : arr) {
            list.add((double) v);
        }
        return list;
    }

    // ── Getters ──

    public String getDocCollection() { return docCollection; }
    public String getDocVectorName() { return docVectorName; }
}
