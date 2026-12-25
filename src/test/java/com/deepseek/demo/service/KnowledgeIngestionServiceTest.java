package com.deepseek.demo.service;

import com.deepseek.demo.store.KnowledgeStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.awaitility.Awaitility.await;

class KnowledgeIngestionServiceTest {
    @TempDir Path directory;
    KnowledgeStore store;
    KnowledgeIngestionService service;
    QdrantClient vectors;
    EmbeddingClient embedding;
    MeiliSearchService meili;

    @BeforeEach void setup() throws Exception {
        store = new KnowledgeStore(new ObjectMapper(), directory.toString());
        vectors = mock(QdrantClient.class);
        embedding = mock(EmbeddingClient.class);
        meili = mock(MeiliSearchService.class);
        when(vectors.getDocCollection()).thenReturn("docs");
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        when(vectors.toVectorParam(any(float[].class), isNull())).thenReturn(List.of(1.0));
        service = new KnowledgeIngestionService(store, vectors, meili, embedding, new FileParser(), new ObjectMapper(), 1500, 300);
    }
    @AfterEach void stop() { service.shutdown(); }
    Map<String, Object> input(String hash) {
        return Map.of("fileName", "same.md", "filePath", "same.md", "fileHash", hash, "fileType", ".md",
                "sections", List.of(Map.of("text", "完整的知识内容", "location", "")));
    }
    Map<String, Object> inputNamed(String name, String hash) {
        return Map.of("fileName", name, "filePath", name, "fileHash", hash, "fileType", ".md",
                "sections", List.of(Map.of("text", "内容-" + name, "location", "")));
    }
    Map<String, Object> finish(Map<String, Object> task) {
        String id = (String) task.get("taskId");
        await().atMost(java.time.Duration.ofSeconds(5)).until(() -> Set.of("SUCCEEDED", "FAILED").contains(store.task(id).get("status")));
        return store.task(id);
    }
    @Test void sameNameDifferentContentCoexistsAndSameContentReuses() throws Exception {
        var first = finish(service.submitText(input("hash1"), null));
        var second = finish(service.submitText(input("hash2"), null));
        assertNotEquals(first.get("docId"), second.get("docId"));
        assertEquals(2, service.documents().size());
        assertTrue(Boolean.TRUE.equals(service.submitText(input("hash1"), null).get("reused")));
        verify(vectors, times(2)).upsertBatch(anyList());
    }
    @Test void embeddingFailureKeepsOldVersionAndDoesNotWriteIndexes() throws Exception {
        var original = finish(service.submitText(input("hash1"), null));
        String id = (String) original.get("docId");
        String batch = (String) store.document(id).get("batchId");
        clearInvocations(vectors, meili);
        when(embedding.embed(anyString())).thenThrow(new IllegalStateException("offline"));
        assertEquals("FAILED", finish(service.submitText(input("hash2"), id)).get("status"));
        assertEquals(batch, store.document(id).get("batchId"));
        verify(vectors, never()).upsertBatch(anyList());
        verify(meili, never()).addDocuments(anyString(), anyList());
    }
    @Test void meiliFailureKeepsOldVersionAndPersistsRollbackIds() throws Exception {
        var original = finish(service.submitText(input("hash1"), null));
        String id = (String) original.get("docId");
        doThrow(new IllegalStateException()).when(meili).addDocuments(anyString(), anyList());
        var failed = finish(service.submitText(input("hash2"), id));
        assertEquals("FAILED", failed.get("status"));
        assertEquals("hash1", store.document(id).get("fileHash"));
        assertFalse(((List<?>) failed.get("cleanupIds")).isEmpty());
    }
    @Test void successfulReplacementDeletesOnlyCapturedOldIds() throws Exception {
        var original = finish(service.submitText(input("hash1"), null));
        String id = (String) original.get("docId");
        when(vectors.scrollIdsByFileId(id)).thenReturn(List.of("old-point"));
        var updated = finish(service.submitText(input("hash2"), id));
        assertEquals("SUCCEEDED", updated.get("status"));
        await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(() -> verify(vectors).deleteDocPoints(List.of("old-point")));
        assertEquals("hash2", store.document(id).get("fileHash"));
        assertNotEquals(original.get("batchId"), updated.get("batchId"));
    }

    @Test void differentNameReplacementPublishesNewDocAndDeletesOld() throws Exception {
        var original = finish(service.submitText(inputNamed("old.md", "hash1"), null));
        String oldId = (String) original.get("docId");
        when(vectors.scrollIdsByFileId(oldId)).thenReturn(List.of("old-point"));

        var replaced = finish(service.submitText(inputNamed("new.md", "hash2"), oldId));
        String newId = (String) replaced.get("docId");

        assertEquals("SUCCEEDED", replaced.get("status"));
        assertNotEquals(oldId, newId);
        assertEquals("new.md", store.document(newId).get("fileName"));
        assertEquals("hash2", store.document(newId).get("fileHash"));
        assertTrue(Boolean.TRUE.equals(store.document(oldId).get("deleted")));
        assertEquals(List.of(newId), service.documents().stream().map(d -> d.get("docId")).toList());
        await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted(() -> verify(vectors).deleteDocPoints(List.of("old-point")));
    }
    @Test void restartMarksInterruptedTaskFailedAndRetainsOldManifest() throws Exception {
        store.publish(Map.of("docId", "id", "batchId", "old"), Map.of("taskId", "prior", "status", "SUCCEEDED"));
        String taskId = UUID.randomUUID().toString();
        store.saveTask(Map.of("taskId", taskId, "docId", "id", "status", "RUNNING", "newIds", List.of("partial")));
        service.recover();
        assertEquals("FAILED", store.task(taskId).get("status"));
        assertEquals("old", store.document("id").get("batchId"));
        assertEquals(List.of("partial"), store.task(taskId).get("cleanupIds"));
    }
    @Test void deleteHidesDocumentEvenWhenCleanupNeedsRetry() throws Exception {
        var created = finish(service.submitText(input("hash1"), null));
        String id = (String) created.get("docId");
        when(vectors.scrollIdsByFileId(id)).thenReturn(List.of("point"));
        doThrow(new IllegalStateException()).when(meili).deleteDocuments(anyString(), anyList());
        assertEquals(true, service.delete(id).get("cleanupPending"));
        assertTrue(service.documents().isEmpty());
        assertEquals(true, store.document(id).get("deleted"));
    }
    @Test void longTextSplitsAndChapterLocationsArePreserved() {
        var chunks = service.chunkSections(List.of(new FileParser.TextSection("第 1 章", "字".repeat(4000))));
        assertEquals(4, chunks.size());
        assertTrue(chunks.stream().allMatch(c -> ((String) c.get("text")).length() <= 1500));
        assertTrue(chunks.stream().allMatch(c -> "第 1 章".equals(c.get("location"))));
        // 章节边界不跨段合并：两章各自成块，location 各归其章
        var shortChapters = service.chunkSections(List.of(new FileParser.TextSection("第 1 章", "第一章"), new FileParser.TextSection("第 2 章", "第二章")));
        assertEquals(2, shortChapters.size());
        assertEquals("第 1 章", shortChapters.get(0).get("location"));
        assertEquals("第 2 章", shortChapters.get(1).get("location"));
        assertFalse(shortChapters.get(0).get("text").toString().contains("LOC:"));
    }

    @Test void chunkBoundsFollowConfiguredMaxAndOverlap() {
        var custom = new KnowledgeIngestionService(store, vectors, meili, embedding, new FileParser(), new ObjectMapper(), 800, 100);
        try {
            var chunks = custom.chunkSections(List.of(new FileParser.TextSection("第 1 章", "字".repeat(2000))));
            assertTrue(chunks.stream().allMatch(c -> ((String) c.get("text")).length() <= 800));
            // 步长 = 800 - 100 = 700：2000 字 → [0,800) [700,1500) [1400,2000)
            assertEquals(3, chunks.size());
        } finally {
            custom.shutdown();
        }
    }
    @Test void concurrentIdenticalSubmissionReusesPendingTask() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(embedding.embed(anyString())).thenAnswer(inv -> { entered.countDown(); gate.await(3, TimeUnit.SECONDS); return new float[]{1}; });
        var first = service.submitText(input("same-hash"), null);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        try {
            var duplicate = service.submitText(input("same-hash"), null);
            assertEquals(first.get("taskId"), duplicate.get("taskId"));
            assertEquals(true, duplicate.get("reused"));
        } finally { gate.countDown(); }
        finish(first);
        verify(embedding, times(1)).embed(anyString());
    }
    @Test void fullQueueRejectsInsteadOfRunningWorkInHttpThread() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(embedding.embed(anyString())).thenAnswer(inv -> { entered.countDown(); gate.await(3, TimeUnit.SECONDS); return new float[]{1}; });
        var first = service.submitText(input("first"), null);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        try {
            for (int i = 0; i < 8; i++) service.submitText(input("queued-" + i), null);
            assertThrows(IllegalArgumentException.class, () -> service.submitText(input("overflow"), null));
        } finally { gate.countDown(); }
        finish(first);
    }
    @Test void rebuildIncludesOnlyPublishedAndLegacyData() throws Exception {
        store.publish(Map.of("docId", "id", "batchId", "published"), Map.of("taskId", "task", "status", "SUCCEEDED"));
        Map<String, Object> active = Map.of("id", "a", "file_path", "id", "batch_id", "published");
        Map<String, Object> pending = Map.of("id", "b", "file_path", "id", "batch_id", "pending");
        Map<String, Object> legacy = Map.of("id", "c", "file_path", "legacy.md");
        when(vectors.allDocuments()).thenReturn(List.of(active, pending, legacy));
        service.sync();
        verify(meili).rebuild("docs", List.of(active, legacy));
    }
    @Test void inFlightReplacementCannotBeDeleted() throws Exception {
        var created = finish(service.submitText(input("hash1"), null));
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(embedding.embed(anyString())).thenAnswer(inv -> { entered.countDown(); gate.await(3, TimeUnit.SECONDS); return new float[]{1}; });
        String id = (String) created.get("docId");
        var replacing = service.submitText(input("hash2"), id);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        try { assertThrows(IllegalArgumentException.class, () -> service.delete(id)); }
        finally { gate.countDown(); }
        finish(replacing);
    }
}
