package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankService.class);

    private static final String RERANK_SYSTEM_PROMPT =
            "你是检索结果重排器。根据用户问题评估每个候选片段的相关性，输出 JSON 数组，"
                    + "每项格式 {\"index\": 候选编号, \"score\": 0 到 10 的分数}，按相关性从高到低排序，不要输出其他内容。";

    private final ILlmService llmService;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final int topN;
    /** 精排提示词中每个候选片段的最大字符数（rag.rerank.candidate-chars，默认 800） */
    private final int candidateTextLimit;

    public RerankService(ILlmService llmService, ObjectMapper objectMapper,
                         @Value("${rag.rerank.enabled:true}") boolean enabled,
                         @Value("${rag.rerank.top-n:10}") int topN,
                         @Value("${rag.rerank.candidate-chars:800}") int candidateTextLimit) {
        this.llmService = llmService;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.topN = topN;
        this.candidateTextLimit = candidateTextLimit;
    }

    /**
     * LLM 精排：按问题对 RRF 候选重新打分排序并取前 limit 条
     *
     * @param query      检索问题
     * @param candidates RRF 融合后的候选片段
     * @param limit      精排后保留条数
     * @return 精排结果；关闭、候选不足或失败时返回原候选
     */
    public List<Map<String, Object>> rerank(String query, List<Map<String, Object>> candidates, int limit) {
        if (!enabled || candidates == null || candidates.size() <= 1) {
            return candidates;
        }
        try {
            List<Map<String, Object>> pool = candidates.subList(0, Math.min(topN, candidates.size()));
            Map<Integer, Double> scores = parseScores(
                    llmService.chatWithSystem(RERANK_SYSTEM_PROMPT, buildPrompt(query, pool)));
            if (scores.isEmpty()) {
                log.warn("Rerank 结果解析为空，降级为原 RRF 顺序: query={}", StringUtils.truncate(query, 50));
                return candidates;
            }
            List<Integer> order = new ArrayList<>();
            for (int i = 1; i <= pool.size(); i++) {
                order.add(i);
            }
            // 未被打分的候选排在有分候选之后，保持原相对顺序；仅实际评分的候选写入 rerank_score 供零分拒答过滤
            order.sort((a, b) -> Double.compare(
                    scores.getOrDefault(b, -1.0), scores.getOrDefault(a, -1.0)));
            List<Map<String, Object>> result = new ArrayList<>();
            for (int i = 0; i < Math.min(limit, order.size()); i++) {
                int index = order.get(i);
                Map<String, Object> candidate = new HashMap<>(pool.get(index - 1));
                if (scores.containsKey(index)) {
                    candidate.put("rerank_score", scores.get(index));
                }
                result.add(candidate);
            }
            log.info("Rerank 完成: query={}, 候选={}, 返回={}",
                    StringUtils.truncate(query, 50), pool.size(), result.size());
            return result;
        } catch (Exception e) {
            log.warn("Rerank 失败，降级为原 RRF 顺序: query={} — {}",
                    StringUtils.truncate(query, 50), e.getMessage());
            return candidates;
        }
    }

    /** 候选按编号拼接进提示词；优先用命中分片原文（matched_text），避免扩展上下文前缀掩盖命中内容 */
    private String buildPrompt(String query, List<Map<String, Object>> candidates) {
        StringBuilder sb = new StringBuilder("用户问题: ").append(query).append("\n\n候选片段:\n");
        for (int i = 0; i < candidates.size(); i++) {
            Map<String, Object> candidate = candidates.get(i);
            Object text = candidate.get("matched_text");
            if (text == null) {
                text = candidate.get("text");
            }
            sb.append('[').append(i + 1).append("] ")
                    .append(StringUtils.truncate(text == null ? "" : text.toString(), candidateTextLimit))
                    .append('\n');
        }
        return sb.toString();
    }

    /** 解析 LLM 返回的 JSON 数组（兼容代码块包裹），得到 候选编号 -> 分数 */
    private Map<Integer, Double> parseScores(String response) {
        if (response == null || response.isBlank()) return Map.of();
        int start = response.indexOf('[');
        int end = response.lastIndexOf(']');
        if (start < 0 || end <= start) return Map.of();
        try {
            JsonNode arr = objectMapper.readTree(response.substring(start, end + 1));
            if (!arr.isArray()) return Map.of();
            Map<Integer, Double> scores = new HashMap<>();
            for (JsonNode item : arr) {
                int index = item.path("index").asInt(-1);
                JsonNode scoreNode = item.path("score");
                if (index > 0 && scoreNode.isNumber()) {
                    scores.put(index, scoreNode.asDouble());
                }
            }
            return scores;
        } catch (Exception e) {
            log.warn("Rerank 结果 JSON 解析失败: {}", StringUtils.truncate(response, 100));
            return Map.of();
        }
    }
}
