package com.deepseek.demo.service;

import com.deepseek.demo.store.KnowledgeStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VectorServiceTest {
    @TempDir Path directory;
    QdrantClient qdrant;
    EmbeddingClient embedding;
    MeiliSearchService meili;
    VectorService service;

    @BeforeEach void setup() throws Exception {
        qdrant = Mockito.mock(QdrantClient.class);
        embedding = Mockito.mock(EmbeddingClient.class);
        meili = Mockito.mock(MeiliSearchService.class);
        service = new VectorService(qdrant, embedding, meili, new KnowledgeStore(new ObjectMapper(), directory.toString()));
        when(qdrant.getDocCollection()).thenReturn("docs");
    }
    Map<String, Object> hit(String id) { return new HashMap<>(Map.of("id", id, "text", "正文", "file_path", "a", "chunk_index", 1, "score", 0.9)); }

    @Test void splitsChineseKeywords() {
        assertEquals(List.of("怎么", "么配", "配置", "redis", "连接"), VectorService.extractKeywords("怎么配置Redis连接？"));
        assertTrue(VectorService.extractKeywords("的").isEmpty());
    }
    @Test void embeddingFailureStillUsesFullText() {
        when(embedding.embed(anyString())).thenThrow(new IllegalStateException("offline"));
        when(meili.search(eq("docs"), anyString(), anyInt(), isNull())).thenReturn(new ArrayList<>(List.of(hit("text"))));
        var result = service.searchDocsWithFullContent("问题", 5);
        assertEquals("DEGRADED", result.status());
        assertEquals(1, result.results().size());
        verify(qdrant, never()).search(anyString(), any(), anyInt(), any(), anyMap());
    }

    @Test void qdrantFailureStillUsesFullText() {
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        when(qdrant.search(anyString(), any(), anyInt(), isNull(), anyMap())).thenThrow(new IllegalStateException());
        when(meili.search(anyString(), anyString(), anyInt(), isNull())).thenReturn(new ArrayList<>(List.of(hit("text"))));
        assertEquals("DEGRADED", service.searchDocsWithFullContent("问题", 5).status());
    }
    @Test void textFailureStillUsesVectors() {
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        when(qdrant.search(anyString(), any(), anyInt(), isNull(), anyMap())).thenReturn(new ArrayList<>(List.of(hit("vector"))));
        when(meili.search(anyString(), anyString(), anyInt(), isNull())).thenThrow(new IllegalStateException());
        assertEquals("vector", service.searchDocsWithFullContent("问题", 5).results().get(0).get("id"));
    }
    @Test void allFailuresAreNotEmptyResults() {
        when(embedding.embed(anyString())).thenThrow(new IllegalStateException());
        when(meili.search(anyString(), anyString(), anyInt(), isNull())).thenThrow(new IllegalStateException());
        assertEquals("UNAVAILABLE", service.searchDocsWithFullContent("问题", 5).status());
    }
    @Test void successfulEmptySearchIsEmpty() {
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        assertEquals("EMPTY", service.searchDocsWithFullContent("问题", 5).status());
    }
    @Test void bothPathwaysMergeSameChunkAndPreserveMatchedText() {
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        when(qdrant.search(anyString(), any(), anyInt(), isNull(), anyMap())).thenReturn(new ArrayList<>(List.of(hit("vector"))));
        when(meili.search(anyString(), anyString(), anyInt(), isNull())).thenReturn(new ArrayList<>(List.of(hit("text"))));
        when(qdrant.scrollWithRange(eq("docs"), eq("a"), eq(0), eq(3), anyMap())).thenReturn("扩展上下文");
        var result = service.searchDocsWithFullContent("问题", 5);
        assertEquals(1, result.results().size());
        assertEquals("正文", result.results().get(0).get("matched_text"));
        assertEquals("扩展上下文", result.results().get(0).get("text"));
        assertTrue(((Number) result.results().get(0).get("score")).doubleValue() > .03);
    }
    @Test void contextExpansionFailureRetainsOriginal() {
        when(embedding.embed(anyString())).thenReturn(new float[]{1});
        when(qdrant.search(anyString(), any(), anyInt(), isNull(), anyMap())).thenReturn(new ArrayList<>(List.of(hit("vector"))));
        when(qdrant.scrollWithRange(anyString(), anyString(), anyInt(), anyInt(), anyMap())).thenThrow(new IllegalStateException());
        var result = service.searchDocsWithFullContent("问题", 5);
        assertEquals("正文", result.results().get(0).get("text"));
        assertEquals("DEGRADED", result.status());
    }

    @Test void unrelatedSearchIsNotBlockedWhileAnotherQueryIsEmbedding() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(embedding.embed("慢查询")).thenAnswer(inv -> {
            entered.countDown();
            release.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return new float[]{1};
        });
        when(embedding.embed("快查询")).thenReturn(new float[]{1});
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var slow = pool.submit(() -> service.searchDocsWithFullContent("慢查询", 5));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var fast = pool.submit(() -> service.searchDocsWithFullContent("快查询", 5));
            assertEquals("EMPTY", fast.get(1, java.util.concurrent.TimeUnit.SECONDS).status());
            assertFalse(slow.isDone());
            release.countDown();
            slow.get(3, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
