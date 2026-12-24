package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class QueryRewriteService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriteService.class);

    private static final int MAX_HISTORY_MESSAGES = 6;
    private static final int MAX_HISTORY_CHARS = 2000;
    private static final String SYSTEM_PROMPT =
            "你是一个检索问题改写器。根据对话历史，把用户的最新问题改写为一个不依赖上下文、可独立用于检索的完整问题。"
                    + "要求：保留原问题意图与关键实体；只输出改写后的问题文本，不要回答问题、不要解释、不要加引号。";

    private final ILlmService llmService;
    private final boolean enabled;

    public QueryRewriteService(ILlmService llmService,
                               @Value("${rag.rewrite.enabled:true}") boolean enabled) {
        this.llmService = llmService;
        this.enabled = enabled;
    }

    /**
     * 多轮指代消解：有对话历史时用 LLM 把最新问题改写为独立检索问题
     *
     * @param question 用户最新问题
     * @param history  对话历史（role/content），可为空
     * @return 改写后的问题；无历史、开关关闭或失败时原样返回
     */
    public String rewrite(String question, List<Map<String, String>> history) {
        if (!enabled || history == null || history.isEmpty()) {
            return question;
        }
        try {
            String rewritten = llmService.chatWithSystem(SYSTEM_PROMPT, buildPrompt(question, history));
            if (rewritten == null || rewritten.isBlank()) {
                log.warn("Query 改写结果为空，降级使用原问题: question={}", StringUtils.truncate(question, 50));
                return question;
            }
            String result = rewritten.strip();
            log.info("Query 改写成功: 原问题={}, 改写后={}",
                    StringUtils.truncate(question, 50), StringUtils.truncate(result, 80));
            return result;
        } catch (Exception e) {
            log.warn("Query 改写失败，降级使用原问题: question={} — {}",
                    StringUtils.truncate(question, 50), e.getMessage());
            return question;
        }
    }

    /** 拼接最近对话历史与最新问题；消息条数与总字符数均受限，超长时优先保留近期对话 */
    private String buildPrompt(String question, List<Map<String, String>> history) {
        int from = Math.max(0, history.size() - MAX_HISTORY_MESSAGES);
        List<String> lines = new ArrayList<>();
        int chars = 0;
        for (int i = history.size() - 1; i >= from; i--) {
            Map<String, String> msg = history.get(i);
            String content = msg.get("content");
            if (content == null || content.isBlank()) continue;
            String role = "assistant".equals(msg.get("role")) ? "助手" : "用户";
            String line = role + ": " + content;
            if (chars + line.length() > MAX_HISTORY_CHARS && !lines.isEmpty()) break;
            lines.add(0, line);
            chars += line.length();
        }
        StringBuilder prompt = new StringBuilder("对话历史：\n");
        for (String line : lines) {
            prompt.append(line).append('\n');
        }
        prompt.append("\n最新问题: ").append(question);
        return prompt.toString();
    }
}
