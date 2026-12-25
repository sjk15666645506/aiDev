package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class FaithfulnessService {

    private static final Logger log = LoggerFactory.getLogger(FaithfulnessService.class);

    private static final int MAX_CONTEXT_CHARS = IVectorSearchService.MAX_CONTEXT_CHARS;
    private static final Set<String> LEVELS = Set.of("HIGH", "MEDIUM", "LOW");
    private static final String SYSTEM_PROMPT =
            "你是答案忠实度校验器。判断待校验回答是否由参考内容支撑，只输出 JSON："
                    + "{\"faithfulness\":\"HIGH|MEDIUM|LOW\",\"reason\":\"简要中文理由\"}。"
                    + "HIGH=回答全部有参考内容依据；MEDIUM=部分有依据或细节有偏差；LOW=回答与参考内容无关或无依据。";

    private final ILlmService llmService;
    private final ObjectMapper objectMapper;
    private final boolean enabled;

    public FaithfulnessService(ILlmService llmService, ObjectMapper objectMapper,
                               @Value("${rag.verify.enabled:true}") boolean enabled) {
        this.llmService = llmService;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
    }

    /**
     * 生成后校验回答是否被参考内容支撑（LLM-as-judge，非流式）
     *
     * @param question 用户原始问题
     * @param answer   LLM 生成的回答
     * @param contexts 参与生成的参考片段
     * @return {"faithfulness": HIGH|MEDIUM|LOW, "reason": "..."}；关闭、无参考内容或校验失败返回 null
     */
    public Map<String, Object> verify(String question, String answer, List<Map<String, Object>> contexts) {
        if (!enabled || contexts == null || contexts.isEmpty()) {
            return null;
        }
        try {
            String raw = llmService.chatWithSystem(SYSTEM_PROMPT, buildPrompt(question, answer, contexts));
            Map<String, Object> result = parse(raw);
            if (result == null) {
                log.warn("忠实度校验结果解析失败，跳过: question={}, raw={}",
                        StringUtils.truncate(question, 50), StringUtils.truncate(raw, 100));
                return null;
            }
            log.info("忠实度校验完成: question={}, faithfulness={}",
                    StringUtils.truncate(question, 50), result.get("faithfulness"));
            return result;
        } catch (Exception e) {
            log.warn("忠实度校验失败，跳过: question={} — {}",
                    StringUtils.truncate(question, 50), e.getMessage());
            return null;
        }
    }

    /** 参考内容受总字符预算约束，避免校验调用本身超长 */
    private String buildPrompt(String question, String answer, List<Map<String, Object>> contexts) {
        StringBuilder contextText = new StringBuilder();
        int budget = MAX_CONTEXT_CHARS;
        for (int i = 0; i < contexts.size() && budget > 0; i++) {
            String text = String.valueOf(contexts.get(i).getOrDefault("text", ""));
            if (text.length() > budget) {
                text = text.substring(0, budget) + "...";
            }
            contextText.append('[').append(i + 1).append("] ").append(text).append('\n');
            budget -= text.length();
        }
        return "参考内容：\n" + contextText
                + "\n用户问题：" + question
                + "\n\n待校验回答：\n" + answer
                + "\n\n请只输出 JSON：{\"faithfulness\":\"HIGH|MEDIUM|LOW\",\"reason\":\"...\"}";
    }

    /** 解析校验结果（兼容代码块包裹），faithfulness 不在 HIGH/MEDIUM/LOW 内视为解析失败 */
    private Map<String, Object> parse(String response) {
        if (response == null || response.isBlank()) return null;
        int start = response.indexOf('{');
        int end = response.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode node = objectMapper.readTree(response.substring(start, end + 1));
            String level = node.path("faithfulness").asText("").toUpperCase();
            if (!LEVELS.contains(level)) return null;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("faithfulness", level);
            result.put("reason", node.path("reason").asText(""));
            return result;
        } catch (Exception e) {
            return null;
        }
    }
}
