package com.deepseek.demo.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

@Component
public class KnowledgeStore {
    private static final Set<String> TERMINAL_STATUSES = Set.of("SUCCEEDED", "FAILED");

    private final ObjectMapper json;
    private final Path directory;
    private final Map<String, Map<String, Object>> documents = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> tasks = new LinkedHashMap<>();

    public KnowledgeStore(ObjectMapper json, @Value("${knowledge.storage-dir:./.aidev-knowledge}") String directory) throws IOException {
        this.json = json;
        this.directory = Path.of(directory).toAbsolutePath();
        Files.createDirectories(this.directory);
        Path state = this.directory.resolve("state.json");
        if (Files.exists(state)) {
            Map<String, Map<String, Map<String, Object>>> saved = json.readValue(state.toFile(), new TypeReference<>() {});
            documents.putAll(saved.getOrDefault("documents", Map.of()));
            tasks.putAll(saved.getOrDefault("tasks", Map.of()));
        }
    }

    public synchronized List<Map<String, Object>> documents() {
        return documents.values().stream().<Map<String, Object>>map(HashMap::new).toList();
    }

    public synchronized Map<String, Object> document(String id) {
        Map<String, Object> doc = documents.get(id);
        return doc == null ? null : new HashMap<>(doc);
    }

    public synchronized Map<String, Object> task(String id) {
        Map<String, Object> task = tasks.get(id);
        return task == null ? null : new HashMap<>(task);
    }

    public synchronized List<Map<String, Object>> tasks() {
        return tasks.values().stream().<Map<String, Object>>map(HashMap::new).toList();
    }

    public synchronized void saveTask(Map<String, Object> task) throws IOException {
        Map<String, Map<String, Object>> next = new LinkedHashMap<>(tasks);
        Map<String, Object> snapshot = new HashMap<>(task);
        if ("SUCCEEDED".equals(snapshot.get("status"))) snapshot.remove("newIds");
        next.put((String) task.get("taskId"), snapshot);
        Iterator<Map<String, Object>> iterator = next.values().iterator();
        while (next.size() > 200 && iterator.hasNext()) {
            Map<String, Object> old = iterator.next();
            if (TERMINAL_STATUSES.contains(old.get("status"))
                    && ((List<?>) old.getOrDefault("cleanupIds", List.of())).isEmpty()) iterator.remove();
        }
        this.persist(documents, next);
        tasks.clear();
        tasks.putAll(next);
    }

    public synchronized void publish(Map<String, Object> document, Map<String, Object> task) throws IOException {
        Map<String, Map<String, Object>> nextDocs = new LinkedHashMap<>(documents);
        Map<String, Map<String, Object>> nextTasks = new LinkedHashMap<>(tasks);
        nextDocs.put((String) document.get("docId"), new HashMap<>(document));
        Map<String, Object> publishedTask = new HashMap<>(task);
        publishedTask.remove("newIds");
        nextTasks.put((String) task.get("taskId"), publishedTask);
        this.persist(nextDocs, nextTasks);
        documents.clear();
        documents.putAll(nextDocs);
        tasks.clear();
        tasks.putAll(nextTasks);
    }

    public Path input(String taskId) {
        return directory.resolve(UUID.fromString(taskId) + ".input.json");
    }

    private void persist(Map<String, Map<String, Object>> docs, Map<String, Map<String, Object>> jobs) throws IOException {
        Path temporary = Files.createTempFile(directory, "state-", ".json");
        try {
            json.writeValue(temporary.toFile(), Map.of("documents", docs, "tasks", jobs));
            Files.move(temporary, directory.resolve("state.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private List<String> liveBatchIds() {
        return documents.values().stream().filter(d -> !Boolean.TRUE.equals(d.get("deleted")))
                .map(d -> (String) d.get("batchId")).filter(Objects::nonNull).toList();
    }

    public synchronized Map<String, Object> vectorFilter() {
        List<String> batches = this.liveBatchIds();
        List<Object> visible = new ArrayList<>();
        if (!batches.isEmpty()) visible.add(Map.of("key", "batch_id", "match", Map.of("any", batches)));
        // 未登记的存量分片仍可读；显式替换或删除后，其旧路径不再参与检索。
        Map<String, Object> legacy = new HashMap<>();
        legacy.put("must", List.of(Map.of("is_empty", Map.of("key", "batch_id"))));
        if (!documents.isEmpty()) legacy.put("must_not", List.of(Map.of("key", "file_path", "match", Map.of("any", new ArrayList<>(documents.keySet())))));
        visible.add(legacy);
        return Map.of("should", visible);
    }

    public synchronized String meiliFilter() throws IOException {
        if (documents.isEmpty()) return tasks.isEmpty() ? null : "batch_id NOT EXISTS";
        List<String> batches = this.liveBatchIds();
        String legacy = "(batch_id NOT EXISTS AND file_path NOT IN " + json.writeValueAsString(documents.keySet()) + ")";
        if (batches.isEmpty()) return legacy;
        return "(batch_id IN " + json.writeValueAsString(batches) + " OR " + legacy + ")";
    }
}
