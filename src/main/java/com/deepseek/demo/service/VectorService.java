package com.deepseek.demo.service;

import com.deepseek.demo.store.KnowledgeStore;
import com.deepseek.demo.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class VectorService implements IVectorSearchService {
    private static final Logger log = LoggerFactory.getLogger(VectorService.class);
    private static final double VECTOR_WEIGHT = 0.6;
    private static final Pattern KEYWORD_SEGMENT_PATTERN = Pattern.compile("[a-zA-Z0-9_\\-+.]+|[\\u4e00-\\u9fff]+");
    private final QdrantClient qdrantClient;
    private final EmbeddingClient embeddingClient;
    private final MeiliSearchService meiliSearchService;
    private final KnowledgeStore store;

    public VectorService(QdrantClient qdrantClient, EmbeddingClient embeddingClient,
                         MeiliSearchService meiliSearchService, KnowledgeStore store) {
        this.qdrantClient = qdrantClient;
        this.embeddingClient = embeddingClient;
        this.meiliSearchService = meiliSearchService;
        this.store = store;
    }

    static List<String> extractKeywords(String query) {
        if (query == null || query.isBlank()) return List.of();
        Set<String> keywords = new LinkedHashSet<>();
        Matcher matcher = KEYWORD_SEGMENT_PATTERN.matcher(query);
        while (matcher.find()) {
            String segment = matcher.group();
            boolean chinese = segment.charAt(0) >= '\u4e00' && segment.charAt(0) <= '\u9fff';
            if (chinese) {
                for (int i = 0; i + 1 < segment.length(); i++) keywords.add(segment.substring(i, i + 2));
            } else keywords.add(segment.toLowerCase(Locale.ROOT));
        }
        return List.copyOf(keywords);
    }

    private static double computeKeywordScore(String text, List<String> keywords) {
        if (keywords.isEmpty() || text == null || text.isBlank()) return 0;
        String lowerText = text.toLowerCase(Locale.ROOT);
        int matches = 0;
        for (String kw : keywords) if (lowerText.contains(kw)) matches++;
        return (double) matches / keywords.size();
    }

    public SearchResultDTO searchHybrid(String question, int limit, String collection, String vectorName) {
        return this.searchHybrid(question, limit, collection, vectorName, store.vectorFilter());
    }

    // 外部 I/O 不占用 KnowledgeStore 锁；同一请求固定使用启动时的过滤快照。
    private SearchResultDTO searchHybrid(String question, int limit, String collection, String vectorName,
                                         Map<String, Object> visibility) {
        List<Map<String, Object>> vectorHits = List.of();
        List<Map<String, Object>> textHits = List.of();
        List<String> warnings = new ArrayList<>();
        try {
            vectorHits = qdrantClient.search(collection, embeddingClient.embed(question), limit * 3, vectorName, visibility);
            List<String> keywords = extractKeywords(question);
            for (Map<String, Object> hit : vectorHits) {
                double vectorScore = ((Number) hit.getOrDefault("score", 0.0)).doubleValue();
                hit.put("hybrid_score", VECTOR_WEIGHT * vectorScore + (1 - VECTOR_WEIGHT)
                        * computeKeywordScore((String) hit.get("text"), keywords));
            }
            vectorHits.sort(Comparator.comparingDouble(h -> -((Number) h.get("hybrid_score")).doubleValue()));
        } catch (Exception e) {
            log.warn("向量检索失败: question={}", StringUtils.truncate(question, 50), e);
            warnings.add("向量检索不可用");
        }
        try {
            textHits = meiliSearchService.search(collection, question, limit * 3, store.meiliFilter());
        } catch (Exception e) {
            log.warn("全文检索失败: question={}", StringUtils.truncate(question, 50), e);
            warnings.add("全文检索不可用");
        }
        List<Map<String, Object>> results = this.rrfMerge(vectorHits, textHits, limit);
        String status = "OK";
        if (warnings.size() == 2) status = "UNAVAILABLE";
        else if (!warnings.isEmpty()) status = "DEGRADED";
        else if (results.isEmpty()) status = "EMPTY";
        log.info("混合检索完成: status={}, count={}, question={}", status, results.size(), StringUtils.truncate(question, 50));
        return new SearchResultDTO(results, status, warnings);
    }

    private List<Map<String, Object>> rrfMerge(List<Map<String, Object>> vectorHits, List<Map<String, Object>> textHits, int limit) {
        Map<String, Double> scores = new LinkedHashMap<>();
        this.addRrfScores(scores, vectorHits);
        this.addRrfScores(scores, textHits);
        Map<String, Map<String, Object>> docs = new LinkedHashMap<>();
        for (Map<String, Object> hit : vectorHits) {
            String key = fusionKey(hit);
            if (key != null) docs.put(key, hit);
        }
        for (Map<String, Object> hit : textHits) {
            String key = fusionKey(hit);
            if (key != null) docs.putIfAbsent(key, hit);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (String key : scores.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(limit).map(Map.Entry::getKey).collect(Collectors.toList())) {
            Map<String, Object> hit = new HashMap<>(docs.get(key));
            hit.put("score", scores.get(key));
            results.add(hit);
        }
        return results;
    }

    private void addRrfScores(Map<String, Double> scores, List<Map<String, Object>> hits) {
        for (int i = 0; i < hits.size(); i++) {
            String key = fusionKey(hits.get(i));
            if (key != null) scores.merge(key, 1.0 / (60 + i), Double::sum);
        }
    }

    private static String fusionKey(Map<String, Object> hit) {
        Object file = hit.get("file_path");
        Object index = hit.get("chunk_index");
        if (file != null && index != null) return file + "#" + index;
        Object id = hit.get("id");
        return id == null ? null : id.toString();
    }

    public SearchResultDTO searchDocsWithFullContent(String question, int limit) {
        Map<String, Object> visibility = store.vectorFilter();
        SearchResultDTO search = this.searchHybrid(question, limit * 2,
                qdrantClient.getDocCollection(), qdrantClient.getDocVectorName(), visibility);
        List<String> warnings = new ArrayList<>(search.warnings());
        for (Map<String, Object> hit : search.results()) {
            hit.put("matched_text", hit.get("text"));
            String file = (String) hit.get("file_path");
            if (file == null) continue;
            int index = ((Number) hit.getOrDefault("chunk_index", 0)).intValue();
            try {
                int start = Math.max(0, index - 2);
                int end = index + 2;
                String context = qdrantClient.scrollWithRange(qdrantClient.getDocCollection(), file, start, end, visibility);
                if (context != null) {
                    hit.put("text", context);
                    hit.put("context_range", "分片 " + start + "–" + end);
                }
            } catch (Exception e) {
                log.warn("上下文扩展失败，保留命中原文: file={}", file, e);
                if (!warnings.contains("上下文扩展不可用，已使用命中原文")) warnings.add("上下文扩展不可用，已使用命中原文");
            }
        }
        String status = search.status();
        if ("OK".equals(status) && !warnings.isEmpty()) status = "DEGRADED";
        return new SearchResultDTO(search.results(), status, warnings);
    }
}
