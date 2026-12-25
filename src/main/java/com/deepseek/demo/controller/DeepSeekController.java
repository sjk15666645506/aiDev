package com.deepseek.demo.controller;

import com.deepseek.demo.util.StringUtils;
import com.deepseek.demo.service.ILlmService;
import com.deepseek.demo.service.IVectorSearchService;
import com.deepseek.demo.service.GeneralRagService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.util.*;
import java.util.function.Consumer;

@RestController
@RequestMapping("/api/chat")
public class DeepSeekController {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekController.class);

    private final ILlmService deepSeekService;
    private final GeneralRagService generalRagService;
    private final IVectorSearchService vectorService;
    private final ObjectMapper objectMapper;

    /**
     * 构造 DeepSeekController
     *
     * @param deepSeekService   DeepSeek LLM 调用服务
     * @param generalRagService 通用 RAG 检索增强服务
     * @param vectorService     向量检索服务
     * @param objectMapper      JSON 序列化/反序列化
     */
    public DeepSeekController(ILlmService deepSeekService,
                              GeneralRagService generalRagService, IVectorSearchService vectorService,
                              ObjectMapper objectMapper) {
        this.deepSeekService = deepSeekService;
        this.generalRagService = generalRagService;
        this.vectorService = vectorService;
        this.objectMapper = objectMapper;
    }

    /**
     * 直接对话（非流式）
     * 请求体: {"message": "你好"}
     * 响应: {"reply": "你好！"}
     */
    @PostMapping
    public Map<String, Object> chat(@RequestBody Map<String, String> request) {
        /** 用户消息内容 */
        String message = request.get("message");
        log.info("收到非流式请求: message={}", StringUtils.truncate(message, 50));
        String reply = deepSeekService.chat(message);
        log.info("非流式响应返回");
        Map<String, Object> result = new HashMap<>();
        result.put("reply", reply);
        return result;
    }

    /**
     * 带系统提示词的非流式对话
     * 请求体: {"system": "你是一个助手", "message": "你好"}
     * 响应: {"reply": "你好！"}
     */
    @PostMapping("/system")
    public Map<String, Object> chatWithSystem(@RequestBody Map<String, String> request) {
        /** 系统提示词（角色设定） */
        String system = request.get("system");
        /** 用户消息内容 */
        String message = request.get("message");
        log.info("收到非流式请求(带系统提示): system={}, message={}",
                StringUtils.truncate(system, 30), StringUtils.truncate(message, 50));
        String reply = deepSeekService.chatWithSystem(system, message);
        log.info("非流式响应返回");
        Map<String, Object> result = new HashMap<>();
        result.put("reply", reply);
        return result;
    }

    /**
     * 流式对话（逐字符返回 JSON lines）
     * 请求体: {"message": "你好"}
     * 响应: SSE 格式，每行 {"reply":"x"}，结束行 {"done":true}
     */
    @PostMapping("/stream")
    public ResponseEntity<StreamingResponseBody> chatStream(@RequestBody Map<String, String> request) {
        /** 用户消息内容 */
        String message = request.get("message");
        log.info("收到流式请求: message={}", StringUtils.truncate(message, 50));

        return streamResponse(
                outputStream -> deepSeekService.chatStream(message, chunk -> writeChunk(chunk, outputStream)),
                "流式响应完成", "流式处理异常");
    }

    /**
     * 带系统提示词的流式对话
     * 请求体: {"system": "你是一个助手", "message": "你好"}
     * 响应: SSE 格式，每行 {"reply":"x"}，结束行 {"done":true}
     */
    @PostMapping("/stream/system")
    public ResponseEntity<StreamingResponseBody> chatStreamWithSystem(@RequestBody Map<String, String> request) {
        /** 系统提示词（角色设定） */
        String system = request.get("system");
        /** 用户消息内容 */
        String message = request.get("message");
        log.info("收到流式请求(带系统提示): system={}, message={}",
                StringUtils.truncate(system, 30), StringUtils.truncate(message, 50));

        return streamResponse(
                outputStream -> deepSeekService.chatStream(system + "\n" + message,
                        chunk -> writeChunk(chunk, outputStream)),
                "流式响应完成", "流式处理异常");
    }

    /**
     * 召回调试（纯检索，不经过 AI）—— 返回混合检索的逐条命中分片，用于查看召回顺序与命中片段
     * 请求体: {"question": "xxx", "limit": 5}
     * 响应: {"results": [{"file_name": "...", "file_path": "...", "location": "第 3 章",
     *        "chunk_index": 2, "score": 0.031, "text": "命中分片原文"}]}
     */
    @PostMapping("/knowledge/search")
    public Map<String, Object> knowledgeSearch(@RequestBody Map<String, Object> request) {
        /** 搜索关键词 / 问题文本 */
        String question = requireQuestion(request);
        /** 返回结果条数，默认 5 */
        int limit = requireLimit(request);
        log.info("收到召回调试请求: question={}, limit={}", StringUtils.truncate(question, 50), limit);

        IVectorSearchService.SearchResultDTO search = vectorService.searchDocsWithFullContent(question, limit);
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> hit : search.results()) {
            // matched_text 是命中分片原文，text 可能已被替换为上下文扩展，调试视图优先展示命中原文
            Object text = hit.get("matched_text");
            if (text == null) text = hit.get("text");
            if (text == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file_name", hit.get("file_name"));
            item.put("file_path", hit.get("file_path"));
            item.put("location", hit.get("location"));
            item.put("chunk_index", hit.get("chunk_index"));
            item.put("score", hit.get("score"));
            item.put("text", text);
            results.add(item);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("results", results);
        result.put("retrieval", Map.of("status", search.status(), "warnings", search.warnings()));
        return result;
    }

    /**
     * 通用知识库问答（非流式）—— 搜索文档库，自动组装完整文档内容
     * 请求体: {"question": "xxx", "limit": 5, "history": [{"role": "user", "content": "..."}]}（history 可选，用于多轮指代消解）
     * 响应: {"reply": "回答", "sources": [{"index": 1, "file_name": "...", "file_path": "...", "chunk_index": 0, "score": 0.016}],
     *       "verification": {"faithfulness": "HIGH|MEDIUM|LOW", "reason": "..."}}（verification 仅在开启校验且成功时返回）
     */
    @PostMapping("/knowledge")
    public Map<String, Object> knowledgeChat(@RequestBody Map<String, Object> request) {
        /** 用户提问 */
        String question = requireQuestion(request);
        /** 检索返回的最大结果数，默认 5 */
        int limit = requireLimit(request);
        /** 对话历史（可选） */
        List<Map<String, String>> history = parseHistory(request.get("history"));
        log.info("收到知识库请求: question={}, limit={}, historySize={}",
                StringUtils.truncate(question, 50), limit, history == null ? 0 : history.size());

        GeneralRagService.RagAnswer answer = generalRagService.ragChat(question, limit, history);
        Map<String, Object> result = new HashMap<>();
        result.put("reply", answer.reply());
        result.put("sources", answer.sources());
        result.put("retrieval", answer.retrieval());
        if (answer.verification() != null) {
            result.put("verification", answer.verification());
        }
        return result;
    }

    /**
     * 通用知识库问答（流式）—— 搜索文档库，自动组装完整文档内容
     * 请求体: {"question": "xxx", "limit": 5, "history": [{"role": "user", "content": "..."}]}（history 可选，用于多轮指代消解）
     * 响应: JSON lines，首行 {"sources": [...]}，随后每行 {"reply":"x"}，结束行 {"done":true}
     */
    @PostMapping("/knowledge/stream")
    public ResponseEntity<StreamingResponseBody> knowledgeChatStream(@RequestBody Map<String, Object> request) {
        /** 用户提问 */
        String question = requireQuestion(request);
        /** 检索返回的最大结果数，默认 5 */
        int limit = requireLimit(request);
        /** 对话历史（可选） */
        List<Map<String, String>> history = parseHistory(request.get("history"));
        log.info("收到知识库流式请求: question={}, limit={}, historySize={}",
                StringUtils.truncate(question, 50), limit, history == null ? 0 : history.size());

        return streamResponse(
                outputStream -> generalRagService.ragChatStream(question, limit, history,
                        sources -> writeSources(sources, outputStream),
                        chunk -> writeChunk(chunk, outputStream),
                        event -> writeEvent(event, outputStream)),
                "知识库流式响应完成", "知识库流式处理异常");
    }

    /** 构造流式响应：执行写出逻辑、写入结束标记并记录完成/异常日志 */
    private ResponseEntity<StreamingResponseBody> streamResponse(Consumer<OutputStream> writer,
                                                                 String doneLog, String errorLog) {
        StreamingResponseBody body = outputStream -> {
            try {
                writer.accept(outputStream);
                writeDone(outputStream);
                log.info(doneLog);
            } catch (RuntimeException e) {
                if (e.getCause() instanceof IOException) {
                    log.info("客户端断开连接");
                } else {
                    log.error(errorLog, e);
                    writeEvent(Map.of("error", "回答生成中断，请重试"), outputStream);
                }
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private String requireQuestion(Map<String, Object> request) {
        if (!(request.get("question") instanceof String question) || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        return question;
    }

    private int requireLimit(Map<String, Object> request) {
        Object raw = request.getOrDefault("limit", 5);
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > 100) {
            throw new IllegalArgumentException("limit 必须为 1–100 的整数");
        }
        return n.intValue();
    }

    /** 解析可选的 history 字段（[{"role":"user","content":"..."}]），缺失或格式非法返回 null */
    private List<Map<String, String>> parseHistory(Object raw) {
        if (!(raw instanceof List<?> list)) return null;
        List<Map<String, String>> history = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> msg) || !(msg.get("content") instanceof String content)) continue;
            Map<String, String> entry = new HashMap<>();
            entry.put("role", msg.get("role") instanceof String role ? role : "user");
            entry.put("content", content);
            history.add(entry);
        }
        return history;
    }

    private void writeChunk(String chunk, OutputStream outputStream) {
        this.writeEvent(Map.of("reply", chunk), outputStream);
    }

    private void writeSources(List<Map<String, Object>> sources, OutputStream outputStream) {
        this.writeEvent(Map.of("sources", sources), outputStream);
    }

    private void writeDone(OutputStream outputStream) {
        this.writeEvent(Map.of("done", true), outputStream);
    }

    private void writeEvent(Map<String, Object> event, OutputStream outputStream) {
        try {
            outputStream.write(objectMapper.writeValueAsBytes(event));
            outputStream.write('\n');
            outputStream.flush();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
