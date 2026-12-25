package com.deepseek.demo.service;

import com.deepseek.demo.store.KnowledgeStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

@Service
public class KnowledgeIngestionService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestionService.class);
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED");
    private final KnowledgeStore store;
    private final QdrantClient vectors;
    private final MeiliSearchService meili;
    private final EmbeddingClient embeddings;
    private final FileParser parser;
    private final ObjectMapper json;
    /** 单块最大字符数（rag.chunk.max-chars，默认 1500） */
    private final int chunkMaxChars;
    /** 块间重叠字符数（rag.chunk.overlap-chars，默认 300） */
    private final int chunkOverlapChars;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), r -> new Thread(r, "knowledge-ingest"));
    private final ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "knowledge-cleanup"));

    public KnowledgeIngestionService(KnowledgeStore store, QdrantClient vectors, MeiliSearchService meili,
                                     EmbeddingClient embeddings, FileParser parser, ObjectMapper json,
                                     @Value("${rag.chunk.max-chars:1500}") int chunkMaxChars,
                                     @Value("${rag.chunk.overlap-chars:300}") int chunkOverlapChars) {
        this.store = store;
        this.vectors = vectors;
        this.meili = meili;
        this.embeddings = embeddings;
        this.parser = parser;
        this.json = json;
        this.chunkMaxChars = chunkMaxChars;
        this.chunkOverlapChars = chunkOverlapChars;
    }

    @PostConstruct
    public void recover() throws IOException {
        for (Map<String, Object> task : store.tasks()) {
            if (!TERMINAL.contains(task.get("status"))) {
                task.put("status", "FAILED");
                task.put("error", "服务重启中断了入库，请重试；原文档保持不变");
                task.put("cleanupIds", task.getOrDefault("newIds", List.of()));
                store.saveTask(task);
                this.deleteInput(task);
            }
        }
        cleanup.scheduleWithFixedDelay(this::retryCleanup, 5, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
        cleanup.shutdownNow();
    }

    public Map<String, Object> submitFile(MultipartFile file, String docId, String filePath) throws Exception {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || file.isEmpty()) throw new IllegalArgumentException("文件不能为空");
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        String suffix = dot >= 0 ? name.substring(dot).toLowerCase(Locale.ROOT) : ".txt";
        if (!suffix.matches("\\.[a-z0-9]{1,12}")) throw new IllegalArgumentException("文件扩展名无效");
        Path upload = Files.createTempFile(store.input(UUID.randomUUID().toString()).getParent(), "upload-", suffix);
        try {
            file.transferTo(upload);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream in = new DigestInputStream(Files.newInputStream(upload), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            Map<String, Object> input = new HashMap<>();
            input.put("fileName", name);
            input.put("filePath", filePath == null || filePath.isBlank() ? name : filePath);
            input.put("fileHash", HexFormat.of().formatHex(digest.digest()));
            input.put("fileType", suffix);
            input.put("upload", upload.toString());
            Map<String, Object> task = this.submit(input, docId);
            if (Boolean.TRUE.equals(task.get("reused"))) Files.deleteIfExists(upload);
            return task;
        } catch (Exception e) {
            Files.deleteIfExists(upload);
            throw e;
        }
    }

    public Map<String, Object> submitText(Map<String, Object> input, String docId) throws IOException {
        return this.submit(input, docId);
    }

    private synchronized Map<String, Object> submit(Map<String, Object> input, String requestedId) throws IOException {
        String name = (String) input.get("fileName");
        String hash = (String) input.get("fileHash");
        for (Map<String, Object> pending : store.tasks()) {
            if (!TERMINAL.contains(pending.get("status")) && Objects.equals(hash, pending.get("fileHash"))
                    && Objects.equals(name, pending.get("fileName")) && Objects.equals(input.get("filePath"), pending.get("filePath"))
                    && (requestedId == null || requestedId.isBlank() || requestedId.equals(pending.get("docId")))) {
                pending.put("reused", true);
                log.info("复用正在执行的入库任务: taskId={}, docId={}", pending.get("taskId"), pending.get("docId"));
                return pending;
            }
        }
        Map<String, Object> target = null;
        if (requestedId != null && !requestedId.isBlank()) {
            target = this.findDocument(requestedId);
            if (target == null) throw new IllegalArgumentException("待替换文档不存在");
        } else {
            for (Map<String, Object> doc : store.documents()) {
                if (!Boolean.TRUE.equals(doc.get("deleted")) && Objects.equals(name, doc.get("fileName"))
                        && Objects.equals(hash, doc.get("fileHash")) && Objects.equals(input.get("filePath"), doc.get("filePath"))) {
                    target = doc;
                    break;
                }
            }
        }
        // 同名同路径视为同一文档的版本更新（保留 docId）；不同名文件替换按“删旧 + 新 UUID 发布”处理，保证 docId 始终与文件对应
        boolean sameFile = target != null
                && Objects.equals(name, target.get("fileName"))
                && Objects.equals(input.get("filePath"), target.get("filePath"));
        String id;
        String replaceOldDocId = null;
        if (target == null) {
            id = UUID.randomUUID().toString();
        } else if (sameFile) {
            id = (String) target.get("docId");
        } else {
            id = UUID.randomUUID().toString();
            replaceOldDocId = (String) target.get("docId");
        }
        for (Map<String, Object> task : store.tasks()) {
            if (!TERMINAL.contains(task.get("status"))
                    && (id.equals(task.get("docId"))
                        || (replaceOldDocId != null && replaceOldDocId.equals(task.get("docId"))))) {
                throw new IllegalArgumentException("该文档正在处理，请等待任务结束");
            }
        }
        if (target != null && sameFile && Objects.equals(hash, target.get("fileHash"))) {
            log.info("文档内容未变，复用入库结果: docId={}", id);
            Map<String, Object> reused = new HashMap<>(target);
            reused.put("status", "SUCCEEDED");
            reused.put("stage", "内容未变");
            reused.put("reused", true);
            return reused;
        }
        String taskId = UUID.randomUUID().toString();
        Map<String, Object> task = new HashMap<>();
        task.put("taskId", taskId);
        task.put("docId", id);
        if (replaceOldDocId != null) {
            task.put("replaceOldDocId", replaceOldDocId);
        }
        task.put("batchId", UUID.randomUUID().toString());
        task.put("fileName", name);
        task.put("fileHash", hash);
        task.put("filePath", input.get("filePath"));
        task.put("status", "QUEUED");
        task.put("stage", "等待处理");
        task.put("completed", 0);
        task.put("total", 0);
        task.put("createdAt", System.currentTimeMillis());
        json.writeValue(store.input(taskId).toFile(), input);
        store.saveTask(task);
        try {
            Map<String, Object> queued = new HashMap<>(task);
            worker.execute(() -> this.run(queued));
        } catch (RejectedExecutionException e) {
            task.put("status", "FAILED");
            task.put("error", "入库队列已满，请稍后重试");
            store.saveTask(task);
            this.deleteInput(task);
            throw new IllegalArgumentException("入库队列已满，请稍后重试", e);
        }
        log.info("文档入库已受理: taskId={}, docId={}", taskId, id);
        return new HashMap<>(task);
    }

    private Map<String, Object> readInput(String taskId) throws IOException {
        return json.readValue(store.input(taskId).toFile(), new TypeReference<>() {});
    }

    private void run(Map<String, Object> task) {
        boolean published = false;
        try {
            String taskId = (String) task.get("taskId");
            Map<String, Object> input = this.readInput(taskId);
            this.progress(task, "解析与分块", 0, 0);
            List<FileParser.TextSection> sections = new ArrayList<>();
            if (input.containsKey("upload")) {
                sections = parser.extractSections(Path.of((String) input.get("upload")));
            } else {
                for (Object raw : (List<?>) input.get("sections")) {
                    Map<?, ?> section = (Map<?, ?>) raw;
                    sections.add(new FileParser.TextSection((String) section.get("location"), (String) section.get("text")));
                }
            }
            List<Map<String, Object>> chunks = this.chunkSections(sections);
            if (chunks.isEmpty()) throw new IllegalArgumentException("文件内容为空或没有可提取文字");
            String docId = (String) task.get("docId");
            String replaceOldDocId = (String) task.get("replaceOldDocId");
            List<String> oldIds = new ArrayList<>(vectors.scrollIdsByFileId(docId));
            if (replaceOldDocId != null) {
                oldIds.addAll(vectors.scrollIdsByFileId(replaceOldDocId));
            }
            List<String> newIds = new ArrayList<>();
            for (int i = 0; i < chunks.size(); i++) {
                newIds.add(UUID.nameUUIDFromBytes((task.get("batchId") + ":" + i).getBytes(StandardCharsets.UTF_8)).toString());
            }
            task.put("newIds", newIds);
            this.progress(task, "向量化", 0, chunks.size());
            List<Map<String, Object>> points = new ArrayList<>();
            List<Map<String, Object>> meiliDocs = new ArrayList<>();
            for (int i = 0; i < chunks.size(); i++) {
                Map<String, Object> payload = new HashMap<>(chunks.get(i));
                payload.put("file_path", docId);
                payload.put("file_name", input.get("fileName"));
                payload.put("file_hash", input.get("fileHash"));
                payload.put("file_type", input.get("fileType"));
                payload.put("batch_id", task.get("batchId"));
                payload.put("chunk_index", i);
                payload.put("total_chunks", chunks.size());
                float[] vector = embeddings.embed((String) payload.get("text"));
                points.add(Map.of("id", newIds.get(i), "payload", payload, "vector", vectors.toVectorParam(vector, vectors.getDocVectorName())));
                Map<String, Object> meiliDoc = new HashMap<>(payload);
                meiliDoc.put("id", newIds.get(i));
                meiliDocs.add(meiliDoc);
                if ((i + 1) % Math.max(1, chunks.size() / 100) == 0 || i + 1 == chunks.size()) {
                    this.progress(task, "向量化", i + 1, chunks.size());
                }
            }
            this.progress(task, "写入双索引", chunks.size(), chunks.size());
            synchronized (meili) {
                vectors.upsertBatch(points);
                meili.ensureIndex(vectors.getDocCollection());
                meili.addDocuments(vectors.getDocCollection(), meiliDocs);
                Map<String, Object> doc = new HashMap<>();
                doc.put("docId", docId);
                for (String key : new String[]{"fileName", "filePath", "fileHash", "fileType"}) doc.put(key, input.get(key));
                doc.put("batchId", task.get("batchId"));
                doc.put("chunks", chunks.size());
                doc.put("updatedAt", System.currentTimeMillis());
                task.put("status", "SUCCEEDED");
                task.put("stage", "已发布");
                task.put("chunks", chunks.size());
                task.put("cleanupIds", oldIds);
                store.publish(doc, task);
                published = true;
                if (replaceOldDocId != null) {
                    // 不同名替换发布成功后再隐藏并清理旧文档，失败时旧文档保持不变
                    Map<String, Object> oldDoc = store.document(replaceOldDocId);
                    if (oldDoc != null) {
                        oldDoc.put("deleted", true);
                        oldDoc.put("updatedAt", System.currentTimeMillis());
                        store.publish(oldDoc, task);
                    }
                }
            }
            this.clean(task);
            log.info("文档发布成功: taskId={}, docId={}, chunks={}", taskId, docId, chunks.size());
        } catch (Exception e) {
            log.error("文档入库异常: taskId={}, published={}", task.get("taskId"), published, e);
            if (!published) {
                task.put("status", "FAILED");
                task.put("error", "入库失败，原文档保持不变，请重试");
                task.put("cleanupIds", task.getOrDefault("newIds", List.of()));
                try { store.saveTask(task); } catch (IOException saveError) { log.error("保存任务失败", saveError); }
            }
        } finally {
            try { this.deleteInput(task); } catch (IOException e) { log.error("清理上传文件失败: taskId={}", task.get("taskId"), e); }
        }
    }

    private void progress(Map<String, Object> task, String stage, int completed, int total) throws IOException {
        task.put("status", "RUNNING");
        task.put("stage", stage);
        task.put("completed", completed);
        task.put("total", total);
        store.saveTask(task);
    }

    public Map<String, Object> task(String id) {
        Map<String, Object> task = store.task(id);
        if (task == null) throw new IllegalArgumentException("任务不存在");
        return task;
    }

    public synchronized List<Map<String, Object>> documents() {
        Map<String, Map<String, Object>> docs = new LinkedHashMap<>();
        for (Map<String, Object> point : vectors.allDocuments()) {
            if (point.containsKey("batch_id")) continue;
            String id = (String) point.get("file_path");
            if (id == null || store.document(id) != null) continue;
            Map<String, Object> doc = docs.computeIfAbsent(id, k -> new HashMap<>(Map.of("docId", id,
                    "filePath", id, "fileName", point.getOrDefault("file_name", id), "chunks", 0)));
            doc.put("chunks", ((Number) doc.get("chunks")).intValue() + 1);
        }
        for (Map<String, Object> doc : store.documents()) {
            if (!Boolean.TRUE.equals(doc.get("deleted"))) docs.put((String) doc.get("docId"), doc);
        }
        return new ArrayList<>(docs.values());
    }

    private Map<String, Object> findDocument(String id) {
        Map<String, Object> known = store.document(id);
        if (known != null) return Boolean.TRUE.equals(known.get("deleted")) ? null : known;
        return this.documents().stream().filter(d -> id.equals(d.get("docId"))).findFirst().orElse(null);
    }

    public synchronized Map<String, Object> delete(String id) throws IOException {
        Map<String, Object> doc = this.findDocument(id);
        if (doc == null) throw new IllegalArgumentException("文档不存在");
        for (Map<String, Object> running : store.tasks()) {
            if (id.equals(running.get("docId")) && !TERMINAL.contains(running.get("status"))) throw new IllegalArgumentException("文档正在处理，暂不能删除");
        }
        Map<String, Object> task = new HashMap<>();
        task.put("taskId", UUID.randomUUID().toString());
        task.put("docId", id);
        task.put("status", "SUCCEEDED");
        task.put("stage", "已从检索移除");
        task.put("cleanupIds", vectors.scrollIdsByFileId(id));
        doc.put("deleted", true);
        synchronized (meili) {
            store.publish(doc, task);
            this.clean(task);
        }
        return Map.of("deleted", id, "cleanupPending", !((List<?>) task.get("cleanupIds")).isEmpty());
    }

    public Map<String, Object> sync() {
        synchronized (meili) {
            List<Map<String, Object>> docs = new ArrayList<>();
            for (Map<String, Object> point : vectors.allDocuments()) {
                Map<String, Object> managed = store.document((String) point.get("file_path"));
                if (managed == null && !point.containsKey("batch_id")) docs.add(point);
                else if (managed != null && !Boolean.TRUE.equals(managed.get("deleted"))
                        && Objects.equals(managed.get("batchId"), point.get("batch_id"))) docs.add(point);
            }
            meili.rebuild(vectors.getDocCollection(), docs);
            return Map.of("documents", docs.size(), "meiliIndex", vectors.getDocCollection());
        }
    }

    private void retryCleanup() {
        for (Map<String, Object> task : store.tasks()) {
            if (TERMINAL.contains(task.get("status"))) this.clean(task);
        }
    }

    @SuppressWarnings("unchecked")
    private void clean(Map<String, Object> task) {
        List<String> ids = (List<String>) task.getOrDefault("cleanupIds", List.of());
        if (ids.isEmpty()) return;
        try {
            synchronized (meili) {
                meili.ensureIndex(vectors.getDocCollection());
                meili.deleteDocuments(vectors.getDocCollection(), ids);
                vectors.deleteDocPoints(ids);
                task.put("cleanupIds", List.of());
                store.saveTask(task);
            }
        } catch (Exception e) {
            log.error("分片清理失败，将自动重试: taskId={}, count={}", task.get("taskId"), ids.size(), e);
        }
    }

    private void deleteInput(Map<String, Object> task) throws IOException {
        Path path = store.input((String) task.get("taskId"));
        if (Files.exists(path)) {
            Map<String, Object> input = this.readInput((String) task.get("taskId"));
            if (input.containsKey("upload")) Files.deleteIfExists(Path.of((String) input.get("upload")));
            Files.deleteIfExists(path);
        }
    }

    List<Map<String, Object>> chunkSections(List<FileParser.TextSection> sections) {
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (FileParser.TextSection section : sections) {
            if (section.text() == null || section.text().isBlank()) continue;
            if (section.text().indexOf('\0') >= 0) throw new IllegalArgumentException("正文不能包含 NUL 字符");
            // 章节/页边界不跨段合并：每个 section 独立分块，location 只归属本段
            String location = section.location() == null ? "" : section.location();
            for (String raw : chunkText(section.text())) {
                String text = raw.replaceAll("\\n{3,}", "\n\n").strip();
                if (!text.isEmpty()) chunks.add(Map.of("text", text, "location", location));
            }
        }
        return chunks;
    }

    private List<String> chunkText(String content) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int step = Math.max(1, chunkMaxChars - chunkOverlapChars);
        for (String paragraph : content.replaceAll("\\r\\n?", "\n").split("\\n\\s*\\n")) {
            String text = paragraph.strip();
            if (text.isEmpty()) continue;
            if (text.length() > chunkMaxChars) {
                if (!current.isEmpty()) { chunks.add(current.toString().strip()); current.setLength(0); }
                for (int from = 0; from < text.length(); from += step) {
                    int to = Math.min(text.length(), from + chunkMaxChars);
                    chunks.add(text.substring(from, to));
                    if (to == text.length()) break;
                }
            } else {
                if (current.length() + text.length() + 2 > chunkMaxChars && !current.isEmpty()) {
                    chunks.add(current.toString().strip());
                    int overlapSize = Math.min(chunkOverlapChars, Math.max(0, chunkMaxChars - text.length() - 4));
                    String overlap = current.substring(Math.max(0, current.length() - overlapSize));
                    current.setLength(0);
                    current.append(overlap).append("\n\n");
                }
                current.append(text).append("\n\n");
            }
        }
        if (!current.isEmpty()) chunks.add(current.toString().strip());
        return chunks;
    }
}
