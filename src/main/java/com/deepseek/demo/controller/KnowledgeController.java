package com.deepseek.demo.controller;

import com.deepseek.demo.service.FileParser;
import com.deepseek.demo.service.MeiliSearchService;
import com.deepseek.demo.service.IVectorSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeController.class);

    /** 文档分片：按段落分割以保持语义完整 */
    private static final int CHUNK_SIZE_DOCS = 1500;
    private static final int CHUNK_OVERLAP_DOCS = 300;

    /** 分段位置标记：拼接解析分段时插入，分块后据此回填 location 并从入库文本中移除（正文不会出现 NUL） */
    private static final Pattern LOCATION_MARKER_PATTERN = Pattern.compile("\0LOC:(.*?)\0");
    /** 位置标签「第 N 页/章」 */
    private static final Pattern LOCATION_LABEL_PATTERN = Pattern.compile("第 (\\d+) (页|章)");

    /** 增量同步 Meilisearch 的默认索引（与 Qdrant 文档集合同名） */
    private static final String DEFAULT_MEILI_INDEX = "aiknowledge-doc";

    private final IVectorSearchService vectorService;
    private final FileParser fileParser;
    private final MeiliSearchService meiliSearchService;

    /** 构造 KnowledgeController
     * @param vectorService       向量检索服务（写入 Qdrant）
     * @param fileParser          文件解析服务（docx/xlsx 等格式）
     * @param meiliSearchService  Meilisearch 全文搜索服务 */
    public KnowledgeController(IVectorSearchService vectorService, FileParser fileParser,
                               MeiliSearchService meiliSearchService) {
        this.vectorService = vectorService;
        this.fileParser = fileParser;
        this.meiliSearchService = meiliSearchService;
    }

    /**
     * 上传文件内容并索引到文档库（aiknowledge_doc）—— 供浏览器直接上传
     * 请求: multipart/form-data，字段名 file
     * 支持格式: .docx .pdf .pptx .xlsx .xls .epub .txt .md .csv .json .xml .yml .yaml .properties .html .css
     * 排除: 图片（走 Python ingestion-pipeline/ingest.py）；扫描版 PDF 无文字层，提取结果为空
     * 分片策略: 按段落分割，每片包含完整段落（~1500字），overlap ~300字
     * docId 使用原文件名，重复上传同名文件会替换旧分片
     */
    @PostMapping("/ingest/upload")
    public Map<String, Object> ingestUpload(@RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            log.info("上传文档被拒绝: 文件为空");
            return error("文件不能为空");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            log.info("上传文档被拒绝: 文件名为空");
            return error("文件名不能为空");
        }
        int dot = originalName.lastIndexOf('.');
        String suffix = dot > -1 ? originalName.substring(dot) : "";
        Path tempFile = Files.createTempFile("aidev-upload-", suffix);
        try {
            file.transferTo(tempFile);
            List<FileParser.TextSection> sections;
            try {
                sections = fileParser.extractSections(tempFile);
            } catch (IOException e) {
                log.info("上传文档解析失败: file={}, reason={}", originalName, e.getMessage());
                return error("文件解析失败: " + e.getMessage());
            }
            boolean hasText = sections.stream().anyMatch(s -> s.text() != null && !s.text().isBlank());
            if (!hasText) {
                log.info("上传文档被拒绝: 文件内容为空, file={}", originalName);
                return error("文件内容为空: " + originalName);
            }
            int chunks = indexContent(sections, originalName);
            Map<String, Object> result = new HashMap<>();
            result.put("chunks", chunks);
            result.put("file", originalName);
            return result;
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /** 已入库文档列表（按文件聚合分片数） */
    @GetMapping("/docs")
    public Map<String, Object> listDocs() {
        List<Map<String, Object>> documents = vectorService.listDocuments();
        log.info("查询已入库文档列表完成: 文件数={}", documents.size());
        Map<String, Object> result = new HashMap<>();
        result.put("documents", documents);
        return result;
    }

    /** 删除指定文件的全部向量分片，并同步删除 Meilisearch 对应文档 */
    @PostMapping("/docs/delete")
    public Map<String, Object> deleteDoc(@RequestBody Map<String, String> request) {
        String filePath = request.get("filePath");
        if (filePath == null || filePath.isEmpty()) {
            log.info("删除文档被拒绝: filePath 为空");
            return error("filePath 不能为空");
        }
        List<String> chunkIds = vectorService.listDocChunkIds(filePath);
        vectorService.deleteDoc(filePath);
        meiliSearchService.deleteDocuments(DEFAULT_MEILI_INDEX, chunkIds);
        log.info("删除文档完成: filePath={}, chunks={}", filePath, chunkIds.size());
        Map<String, Object> result = new HashMap<>();
        result.put("deleted", filePath);
        return result;
    }

    /** 单块入库草稿：正文 + 来源位置（页/章，跨段时为起始–结束范围） */
    private record IndexChunk(String text, String location) {}

    /** 分块并写入 Qdrant，同时增量维护 Meilisearch（只处理本文件：删旧分片文档、写入新分片文档）
     * 解析分段带 location 时，用 NUL 标记拼入后按分块归属回填，并剥离标记避免污染向量文本 */
    private int indexContent(List<FileParser.TextSection> sections, String docId) {
        StringBuilder content = new StringBuilder();
        for (FileParser.TextSection section : sections) {
            if (section.text() == null || section.text().isBlank()) continue;
            if (content.length() > 0) content.append("\n\n");
            if (section.location() != null && !section.location().isBlank()) {
                content.append('\0').append("LOC:").append(section.location()).append('\0').append('\n');
            }
            content.append(section.text());
        }

        List<IndexChunk> drafts = new ArrayList<>();
        String previousLocation = null;
        for (String rawChunk : chunkDocText(content.toString())) {
            Matcher matcher = LOCATION_MARKER_PATTERN.matcher(rawChunk);
            String firstLocation = null;
            String lastLocation = null;
            while (matcher.find()) {
                if (firstLocation == null) firstLocation = matcher.group(1);
                lastLocation = matcher.group(1);
            }
            String text = matcher.replaceAll("").replaceAll("\\n{3,}", "\n\n").strip();
            if (text.isEmpty()) continue;
            if (firstLocation == null) {
                // 超长段/页被硬切后的分片不含标记，继承上一分片位置
                firstLocation = previousLocation;
                lastLocation = previousLocation;
            } else {
                previousLocation = lastLocation;
            }
            drafts.add(new IndexChunk(text, formatLocation(firstLocation, lastLocation)));
        }

        // 先记录并清理该文档旧分片，避免重复入库或失败重试留下重复数据
        List<String> oldChunkIds = vectorService.listDocChunkIds(docId);
        vectorService.deleteDoc(docId);

        String fileName = docId.contains("/") ? docId.substring(docId.lastIndexOf('/') + 1) : docId;
        List<Map<String, Object>> meiliDocs = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            IndexChunk draft = drafts.get(i);
            String chunkId = UUID.randomUUID().toString();
            vectorService.upsertDoc(chunkId, draft.text(), docId, i, drafts.size(), draft.location());
            Map<String, Object> meiliDoc = new HashMap<>();
            meiliDoc.put("id", chunkId);
            meiliDoc.put("text", draft.text());
            meiliDoc.put("file_path", docId);
            meiliDoc.put("file_name", fileName);
            meiliDoc.put("chunk_index", i);
            meiliDoc.put("location", draft.location() == null ? "" : draft.location());
            meiliDocs.add(meiliDoc);
        }

        // 增量同步 Meilisearch：仅替换本文件的分片文档，历史其他文件不受影响
        meiliSearchService.deleteDocuments(DEFAULT_MEILI_INDEX, oldChunkIds);
        meiliSearchService.addDocuments(DEFAULT_MEILI_INDEX, meiliDocs);
        return drafts.size();
    }

    /** 合并跨段位置：同单位且递增则显示范围（如「第 12–14 页」），否则取起始位置 */
    private String formatLocation(String start, String end) {
        if (start == null) return null;
        if (end == null || start.equals(end)) return start;
        Matcher startMatcher = LOCATION_LABEL_PATTERN.matcher(start);
        Matcher endMatcher = LOCATION_LABEL_PATTERN.matcher(end);
        if (startMatcher.matches() && endMatcher.matches()
                && startMatcher.group(2).equals(endMatcher.group(2))
                && Integer.parseInt(endMatcher.group(1)) > Integer.parseInt(startMatcher.group(1))) {
            return "第 " + startMatcher.group(1) + "–" + endMatcher.group(1) + " " + startMatcher.group(2);
        }
        return start;
    }

    /** 将文档文本按段落分块，每块包含完整段落
     * @param content 文档原始文本
     * @return 分块列表 */
    private List<String> chunkDocText(String content) {
        if (content.isBlank()) return Collections.emptyList();

        // 先按段落分割（连续两个及以上换行视为段落分隔）
        String normalized = content.replaceAll("\r\n?", "\n");
        String[] paragraphs = normalized.split("\n\\s*\n", -1);
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String para : paragraphs) {
            String stripped = para.strip();
            if (stripped.isEmpty()) continue;

            // 超长段落（大表格/代码块）按块大小硬切，否则 embedding 会超出模型上下文
            if (stripped.length() > CHUNK_SIZE_DOCS) {
                if (current.length() > 0) {
                    chunks.add(current.toString().strip());
                    current = new StringBuilder();
                }
                chunks.addAll(splitLongParagraph(stripped));
                continue;
            }

            String toAppend = stripped + "\n\n";
            // 如果当前块加上新段落超出上限，且当前块已有内容
            if (current.length() + toAppend.length() > CHUNK_SIZE_DOCS && current.length() > 0) {
                chunks.add(current.toString().strip());
                // overlap：保留末尾若干完整段落
                String overlap = trimToLastParagraphs(current.toString(), CHUNK_OVERLAP_DOCS);
                current = new StringBuilder(overlap);
                if (overlap.length() > 0) current.append('\n');
            }
            current.append(stripped).append("\n\n");
        }
        if (current.length() > 0) {
            chunks.add(current.toString().strip());
        }

        return chunks;
    }

    /** 将超长段落按「块大小 - 重叠」步长硬切，相邻片保留 overlap 字符 */
    private List<String> splitLongParagraph(String paragraph) {
        List<String> pieces = new ArrayList<>();
        int step = CHUNK_SIZE_DOCS - CHUNK_OVERLAP_DOCS;
        for (int start = 0; start < paragraph.length(); start += step) {
            int end = Math.min(paragraph.length(), start + CHUNK_SIZE_DOCS);
            pieces.add(paragraph.substring(start, end));
            if (end == paragraph.length()) break;
        }
        return pieces;
    }

    /** 从文本末尾保留完整段落直至达到目标长度
     * @param text      原始文本
     * @param targetLen 目标长度
     * @return 截断后的文本 */
    private String trimToLastParagraphs(String text, int targetLen) {
        if (text.length() <= targetLen) return text;
        String[] paragraphs = text.split("\n\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = paragraphs.length - 1; i >= 0 && sb.length() < targetLen; i--) {
            String p = paragraphs[i].strip();
            if (!p.isEmpty()) {
                sb.insert(0, p + "\n\n");
            }
        }
        return sb.toString().strip();
    }

    /** 全量重建 Qdrant aiknowledge_doc → Meilisearch（修复/对账用；日常上传与删除已增量同步，无需重复调用）
     * @param request 请求体：{collection, meiliIndex, limit}
     * @return 同步结果 */
    @PostMapping("/sync/meilisearch")
    public Map<String, Object> syncToMeilisearch(@RequestBody Map<String, String> request) {
        String collection = request.getOrDefault("collection", "aiknowledge-doc");
        String meiliIndex = request.getOrDefault("meiliIndex", collection);
        int pageSize = Integer.parseInt(request.getOrDefault("limit", "1000"));

        log.info("开始同步 Qdrant[{}] → Meilisearch[{}]", collection, meiliIndex);

        try {
            RestTemplate restClient = new RestTemplate();
            String meiliUrl = "http://localhost:7700/indexes/" + meiliIndex + "/documents";
            // 清空 Meilisearch 索引，避免残留已删除文档
            restClient.exchange(meiliUrl, HttpMethod.DELETE, null, JsonNode.class);
            log.info("已清空 Meilisearch[{}] 现有数据", meiliIndex);

            String scrollUrl = "http://localhost:" + vectorService.getQdrantPort()
                    + "/collections/" + collection + "/points/scroll";

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            int totalSynced = 0;
            // 同步计数按分片统计，同时按 file_path 去重统计文件数供前端展示
            Set<String> syncedFiles = new HashSet<>();
            JsonNode nextOffset = null;

            do {
                Map<String, Object> scrollBody = new HashMap<>();
                scrollBody.put("limit", pageSize);
                scrollBody.put("with_payload", true);
                scrollBody.put("with_vectors", false);
                if (nextOffset != null) {
                    scrollBody.put("offset", nextOffset);
                }

                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(scrollBody, headers);
                ResponseEntity<JsonNode> response = restClient.postForEntity(scrollUrl, entity, JsonNode.class);
                JsonNode result = response.getBody().path("result");
                JsonNode points = result.path("points");

                if (!points.isArray() || points.size() == 0) break;

                List<Map<String, Object>> docs = new ArrayList<>();
                for (JsonNode pt : points) {
                    JsonNode pl = pt.path("payload");
                    Map<String, Object> doc = new HashMap<>();
                    doc.put("id", pt.path("id").asText());
                    doc.put("text", payloadText(pl, "text", "content"));
                    String filePath = payloadText(pl, "file_path", "filePath");
                    doc.put("file_path", filePath);
                    if (!filePath.isEmpty()) {
                        syncedFiles.add(filePath);
                    }
                    doc.put("file_name", payloadText(pl, "file_name", "fileName"));
                    doc.put("location", pl.path("location").asText(""));
                    doc.put("chunk_index", payloadInt(pl, "chunk_index", "chunkIndex"));
                    doc.put("file_type", pl.path("file_type").asText(""));
                    doc.put("file_hash", pl.path("file_hash").asText(""));
                    docs.add(doc);
                }

                HttpEntity<List<Map<String, Object>>> meiliEntity = new HttpEntity<>(docs, headers);
                restClient.postForEntity(meiliUrl, meiliEntity, JsonNode.class);

                totalSynced += docs.size();
                log.info("同步进度: {} 条写入 Meilisearch[{}]", totalSynced, meiliIndex);

                nextOffset = result.path("next_page_offset");
            } while (nextOffset != null && !nextOffset.isNull());

            log.info("同步完成: 共 {} 条文档写入 Meilisearch[{}]", totalSynced, meiliIndex);
            Map<String, Object> result = new HashMap<>();
            result.put("sync", collection);
            result.put("documents", totalSynced);
            result.put("files", syncedFiles.size());
            result.put("meiliIndex", meiliIndex);
            return result;
        } catch (Exception e) {
            log.error("同步失败: {}", e.getMessage());
            return error("同步失败: " + e.getMessage());
        }
    }

    /** 读取 payload 中首选字段（缺失时回退 fallbackKey）的文本值，均缺失返回 "" */
    private String payloadText(JsonNode payload, String key, String fallbackKey) {
        if (payload.has(key)) return payload.get(key).asText();
        if (payload.has(fallbackKey)) return payload.get(fallbackKey).asText();
        return "";
    }

    /** 读取 payload 中首选字段（缺失时回退 fallbackKey）的整数值，均缺失返回 0 */
    private int payloadInt(JsonNode payload, String key, String fallbackKey) {
        if (payload.has(key)) return payload.get(key).asInt();
        if (payload.has(fallbackKey)) return payload.get(fallbackKey).asInt();
        return 0;
    }

    /** 返回错误响应
     * @param msg 错误描述
     * @return {"error": msg} */
    private Map<String, Object> error(String msg) {
        Map<String, Object> result = new HashMap<>();
        result.put("error", msg);
        return result;
    }
}
