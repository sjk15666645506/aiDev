package com.deepseek.demo.service;

import com.deepseek.demo.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
public class GeneralRagService {

    private static final Logger log = LoggerFactory.getLogger(GeneralRagService.class);

    private final IVectorSearchService vectorService;
    private final ILlmService deepSeekService;
    private final QueryRewriteService queryRewriteService;
    private final RerankService rerankService;
    private final FaithfulnessService faithfulnessService;
    private final double scoreThreshold;

    /**
     * 构造 GeneralRagService
     *
     * @param vectorService       向量检索服务（Qdrant + Meilisearch 混合检索）
     * @param deepSeekService     DeepSeek LLM 调用服务
     * @param queryRewriteService 多轮指代消解改写服务
     * @param rerankService       LLM 精排服务
     * @param faithfulnessService 回答忠实度校验服务
     * @param scoreThreshold      检索结果最低分数阈值（rag.score-threshold，默认 0.01）
     */
    public GeneralRagService(IVectorSearchService vectorService, ILlmService deepSeekService,
                             QueryRewriteService queryRewriteService, RerankService rerankService,
                             FaithfulnessService faithfulnessService,
                             @Value("${rag.score-threshold:0.01}") double scoreThreshold) {
        this.vectorService = vectorService;
        this.deepSeekService = deepSeekService;
        this.queryRewriteService = queryRewriteService;
        this.rerankService = rerankService;
        this.faithfulnessService = faithfulnessService;
        this.scoreThreshold = scoreThreshold;
    }

    /**
     * 通用知识库问答（非流式）
     *
     * @param question 用户问题
     * @param limit    检索返回的最大结果数
     * @param history  对话历史（可选，用于多轮指代消解）
     * @return LLM 回答文本与引用来源
     */
    public RagAnswer ragChat(String question, int limit, List<Map<String, String>> history) {
        log.info("通用知识库请求: question={}, limit={}, historySize={}",
                StringUtils.truncate(question, 50), limit, history == null ? 0 : history.size());

        String retrievalQuery = queryRewriteService.rewrite(question, history);
        List<Map<String, Object>> contexts = retrieveContexts(retrievalQuery, limit);
        String systemPrompt = buildSystemPrompt(contexts);

        log.info("通用知识库发送给DeepSeek: contextCount={}", contexts.size());
        String reply = deepSeekService.chatWithSystem(systemPrompt, question);
        Map<String, Object> verification = faithfulnessService.verify(question, reply, contexts);
        return new RagAnswer(reply, buildSources(contexts), verification);
    }

    /**
     * 通用知识库流式问答
     *
     * @param question  用户问题
     * @param limit     检索返回的最大结果数
     * @param history   对话历史（可选，用于多轮指代消解）
     * @param onSources 检索完成后回调引用来源（先于回答内容输出）
     * @param onContent 逐字符回调接收 LLM 输出
     */
    public void ragChatStream(String question, int limit, List<Map<String, String>> history,
                              Consumer<List<Map<String, Object>>> onSources,
                              Consumer<String> onContent) {
        log.info("通用知识库流式请求: question={}, limit={}, historySize={}",
                StringUtils.truncate(question, 50), limit, history == null ? 0 : history.size());

        String retrievalQuery = queryRewriteService.rewrite(question, history);
        List<Map<String, Object>> contexts = retrieveContexts(retrievalQuery, limit);
        String systemPrompt = buildSystemPrompt(contexts);

        log.info("通用知识库流式发送给DeepSeek: contextCount={}", contexts.size());
        onSources.accept(buildSources(contexts));
        deepSeekService.chatStream(systemPrompt + "\n\n用户问题: " + question, onContent);
    }

    /** 检索知识库：混合检索 → LLM 精排 → 阈值过滤与截断 */
    private List<Map<String, Object>> retrieveContexts(String question, int limit) {
        List<Map<String, Object>> candidates = rerankService.rerank(
                question, vectorService.searchDocsWithFullContent(question, limit), limit);
        List<Map<String, Object>> contexts = filterAndTruncate(candidates);
        return contexts == null ? List.of() : contexts;
    }

    /** 从上下文生成引用来源列表，index 与提示词中的 [编号] 一一对应 */
    private List<Map<String, Object>> buildSources(List<Map<String, Object>> contexts) {
        List<Map<String, Object>> sources = new ArrayList<>();
        for (int i = 0; i < contexts.size(); i++) {
            Map<String, Object> ctx = contexts.get(i);
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("index", i + 1);
            source.put("file_name", ctx.get("file_name"));
            source.put("file_path", ctx.get("file_path"));
            source.put("chunk_index", ctx.get("chunk_index"));
            source.put("score", ctx.get("score"));
            sources.add(source);
        }
        return sources;
    }

    /**
     * 过滤低分结果并截断上下文
     */
    private List<Map<String, Object>> filterAndTruncate(List<Map<String, Object>> contexts) {
        if (contexts == null || contexts.isEmpty()) return contexts;
        // 阈值可配（rag.score-threshold），RRF 得分范围约 0.006~0.033（见 rrfMerge k=60）
        List<Map<String, Object>> filtered = contexts.stream()
                .filter(ctx -> ((Number) ctx.getOrDefault("score", 0.0)).doubleValue() >= scoreThreshold)
                .collect(Collectors.toList());
        if (filtered.isEmpty()) {
            log.warn("所有结果均低于 score 阈值({})，降级为纯 LLM 回答", scoreThreshold);
        }
        return IVectorSearchService.truncateContexts(filtered, IVectorSearchService.MAX_CONTEXT_CHARS);
    }

    /**
     * 构建 RAG 系统提示词，将检索结果拼入上下文
     *
     * @param contexts 检索到的知识片段列表
     * @return 组装后的系统提示词，空上下文时降级为纯 LLM 回答
     */
    private String buildSystemPrompt(List<Map<String, Object>> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return "你是一个智能助手，请根据你的知识回答用户的问题。如果不知道，请如实告知。";
        }

        StringBuilder contextText = new StringBuilder();
        for (int i = 0; i < contexts.size(); i++) {
            if (i > 0) contextText.append("\n\n---\n\n");
            Map<String, Object> ctx = contexts.get(i);
            contextText.append('[').append(i + 1).append(']');
            String source = (String) ctx.get("file_name");
            if (source != null) {
                contextText.append(" 来源: ").append(source);
            }
            contextText.append('\n').append(ctx.get("text"));
        }

        return "你是一个智能知识库助手。请基于以下参考内容回答用户的问题。" +
                "如果参考内容不足以回答问题，请如实告知。" +
                "请用中文回答，引用参考内容时用 [编号] 标注来源。\n\n参考内容：\n" + contextText;
    }

    /** RAG 非流式问答结果：回答文本、引用来源列表与忠实度校验（校验关闭或失败时为 null） */
    public record RagAnswer(String reply, List<Map<String, Object>> sources,
                            Map<String, Object> verification) {
    }

}
