package com.deepseek.demo.controller;

import com.deepseek.demo.service.KnowledgeIngestionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {
    private final KnowledgeIngestionService ingestion;

    public KnowledgeController(KnowledgeIngestionService ingestion) {
        this.ingestion = ingestion;
    }

    @PostMapping("/ingest/upload")
    public ResponseEntity<Map<String, Object>> ingestUpload(@RequestParam("file") MultipartFile file,
                                                           @RequestParam(value = "docId", required = false) String docId,
                                                           @RequestParam(value = "filePath", required = false) String filePath) throws Exception {
        return ResponseEntity.accepted().body(ingestion.submitFile(file, docId, filePath));
    }

    @PostMapping("/ingest/text")
    public ResponseEntity<Map<String, Object>> ingestText(@RequestBody Map<String, Object> request) throws Exception {
        String[] requiredKeys = {"fileName", "filePath", "fileType", "fileHash"};
        for (String key : requiredKeys) {
            if (!(request.get(key) instanceof String text) || text.isBlank()) throw new IllegalArgumentException(key + " 不能为空");
        }
        if (!((String) request.get("fileHash")).matches("[a-fA-F0-9]{32,64}")) throw new IllegalArgumentException("文件 hash 格式无效");
        if (!(request.get("sections") instanceof List<?> sections) || sections.isEmpty() || sections.size() > 10000) {
            throw new IllegalArgumentException("sections 必须为非空分段列表，最多 10000 段");
        }
        long chars = 0;
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (Object item : sections) {
            if (!(item instanceof Map<?, ?> section) || !(section.get("text") instanceof String text)) {
                throw new IllegalArgumentException("分段 text 必须为字符串");
            }
            if (text.indexOf('\0') >= 0) throw new IllegalArgumentException("正文不能包含 NUL 字符");
            Object location = section.get("location");
            if (location != null && (!(location instanceof String label) || label.indexOf('\0') >= 0)) {
                throw new IllegalArgumentException("分段 location 格式无效");
            }
            chars += text.length();
            normalized.add(Map.of("text", text, "location", location == null ? "" : location));
        }
        if (chars > 50_000_000) throw new IllegalArgumentException("文档内容超过 50MB 字符限制");
        Object docId = request.get("docId");
        if (docId != null && !(docId instanceof String)) throw new IllegalArgumentException("docId 必须为字符串");
        Map<String, Object> input = new HashMap<>();
        for (String key : requiredKeys) input.put(key, request.get(key));
        input.put("sections", normalized);
        return ResponseEntity.accepted().body(ingestion.submitText(input, (String) docId));
    }

    @GetMapping("/ingest/tasks/{taskId}")
    public Map<String, Object> task(@PathVariable("taskId") String taskId) {
        return ingestion.task(taskId);
    }

    @GetMapping("/docs")
    public Map<String, Object> listDocs() {
        return Map.of("documents", ingestion.documents());
    }

    @PostMapping("/docs/delete")
    public Map<String, Object> deleteDoc(@RequestBody Map<String, String> request) throws Exception {
        String id = request.get("docId");
        if (id == null || id.isBlank()) throw new IllegalArgumentException("docId 不能为空");
        return ingestion.delete(id);
    }

    @PostMapping("/sync/meilisearch")
    public Map<String, Object> syncToMeilisearch() {
        return ingestion.sync();
    }
}
