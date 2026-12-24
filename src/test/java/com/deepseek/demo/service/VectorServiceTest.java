package com.deepseek.demo.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class VectorServiceTest {

    @Mock
    private QdrantClient qdrantClient;
    @Mock
    private EmbeddingClient embeddingClient;
    @Mock
    private MeiliSearchService meiliSearchService;

    private VectorService vectorService;

    @BeforeEach
    void setUp() {
        vectorService = new VectorService(qdrantClient, embeddingClient, meiliSearchService);
    }

    @Test
    void shouldSplitChineseIntoBigramsAndKeepWords() {
        assertEquals(List.of("怎么", "么配", "配置", "redis", "连接"),
                VectorService.extractKeywords("怎么配置Redis连接？"));
    }

    @Test
    void shouldIgnoreSingleChineseCharAndBlankQuery() {
        assertTrue(VectorService.extractKeywords("的").isEmpty());
        assertTrue(VectorService.extractKeywords("  ").isEmpty());
    }

    @Test
    void shouldKeepSemanticResultWithoutLiteralKeywordMatch() {
        when(embeddingClient.embed(anyString())).thenReturn(new float[]{1f, 0f});
        Map<String, Object> hit = new HashMap<>();
        hit.put("id", "p1");
        hit.put("text", "Qdrant 连接失败时检查容器状态");
        hit.put("score", 0.9);
        when(qdrantClient.search(eq("aiknowledge-doc"), any(float[].class), eq(3), isNull()))
                .thenAnswer(inv -> new ArrayList<>(List.of(new HashMap<>(hit))));
        when(meiliSearchService.search("aiknowledge-doc", "向量库挂了怎么办", 3))
                .thenReturn(Collections.emptyList());

        List<Map<String, Object>> merged = vectorService.searchHybrid(
                "向量库挂了怎么办", 1, "aiknowledge-doc", null);

        assertEquals(1, merged.size());
        assertEquals("p1", merged.get(0).get("id"));
    }

    @Test
    void shouldDelegateDeleteDocToQdrant() {
        vectorService.deleteDoc("doc-1");

        verify(qdrantClient).deleteByFileId("doc-1");
    }
}
