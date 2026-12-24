package com.deepseek.demo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GeneralRagServiceTest {

    @Mock
    private IVectorSearchService vectorService;
    @Mock
    private ILlmService deepSeekService;
    @Mock
    private QueryRewriteService queryRewriteService;
    @Mock
    private RerankService rerankService;
    @Mock
    private FaithfulnessService faithfulnessService;

    private GeneralRagService newService(double threshold) {
        return new GeneralRagService(vectorService, deepSeekService,
                new QueryRewriteService(deepSeekService, false),
                new RerankService(deepSeekService, new ObjectMapper(), false, 10),
                new FaithfulnessService(deepSeekService, new ObjectMapper(), false),
                threshold);
    }

    @Test
    void shouldFilterContextsBelowConfiguredThreshold() {
        Map<String, Object> low = new HashMap<>();
        low.put("text", "低分片段");
        low.put("file_name", "低分文档");
        low.put("score", 0.005);
        Map<String, Object> high = new HashMap<>();
        high.put("text", "高分片段");
        high.put("file_name", "高分文档");
        high.put("score", 0.02);
        when(vectorService.searchDocsWithFullContent("问题", 5))
                .thenReturn(new ArrayList<>(List.of(low, high)));
        when(deepSeekService.chatWithSystem(anyString(), anyString())).thenReturn("回答");

        GeneralRagService.RagAnswer answer = newService(0.01).ragChat("问题", 5, null);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(deepSeekService).chatWithSystem(promptCaptor.capture(), eq("问题"));
        String systemPrompt = promptCaptor.getValue();
        assertTrue(systemPrompt.contains("高分片段"));
        assertFalse(systemPrompt.contains("低分片段"));
        assertTrue(systemPrompt.contains("[1] 来源: 高分文档"));
        assertEquals("回答", answer.reply());
        assertEquals(1, answer.sources().size());
        assertEquals(1, answer.sources().get(0).get("index"));
        assertEquals("高分文档", answer.sources().get(0).get("file_name"));
    }

    @Test
    void shouldFallBackWhenAllContextsBelowThreshold() {
        Map<String, Object> low = new HashMap<>();
        low.put("text", "低分片段");
        low.put("score", 0.005);
        when(vectorService.searchDocsWithFullContent("问题", 5))
                .thenReturn(new ArrayList<>(List.of(low)));
        when(deepSeekService.chatWithSystem(anyString(), eq("问题"))).thenReturn("回答");

        GeneralRagService.RagAnswer answer = newService(0.03).ragChat("问题", 5, null);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(deepSeekService).chatWithSystem(promptCaptor.capture(), eq("问题"));
        assertFalse(promptCaptor.getValue().contains("参考内容"));
        assertTrue(answer.sources().isEmpty());
    }

    @Test
    void streamShouldEmitSourcesBeforeContent() {
        Map<String, Object> high = new HashMap<>();
        high.put("text", "高分片段");
        high.put("file_name", "高分文档");
        high.put("score", 0.02);
        when(vectorService.searchDocsWithFullContent("问题", 5))
                .thenReturn(new ArrayList<>(List.of(high)));

        List<List<Map<String, Object>>> emittedSources = new ArrayList<>();
        List<String> content = new ArrayList<>();
        newService(0.01).ragChatStream("问题", 5, null, emittedSources::add, content::add);

        assertEquals(1, emittedSources.size());
        assertEquals("高分文档", emittedSources.get(0).get(0).get("file_name"));
        verify(deepSeekService).chatStream(contains("[1] 来源: 高分文档"), any());
    }

    @Test
    void shouldRetrieveWithRewrittenQueryAndRerankOrder() {
        List<Map<String, String>> history = List.of(Map.of("role", "user", "content", "向量库怎么部署"));
        Map<String, Object> a = new HashMap<>();
        a.put("text", "A 片段");
        a.put("file_name", "a.md");
        a.put("score", 0.03);
        Map<String, Object> b = new HashMap<>();
        b.put("text", "B 片段");
        b.put("file_name", "b.md");
        b.put("score", 0.02);
        when(queryRewriteService.rewrite("它挂了吗", history)).thenReturn("Qdrant 挂了吗");
        when(vectorService.searchDocsWithFullContent("Qdrant 挂了吗", 5))
                .thenReturn(new ArrayList<>(List.of(a, b)));
        when(rerankService.rerank(eq("Qdrant 挂了吗"), anyList(), eq(5)))
                .thenReturn(new ArrayList<>(List.of(b, a)));
        when(deepSeekService.chatWithSystem(anyString(), eq("它挂了吗"))).thenReturn("回答");
        Map<String, Object> verification = Map.of("faithfulness", "HIGH", "reason", "有依据");
        when(faithfulnessService.verify(anyString(), eq("回答"), anyList())).thenReturn(verification);

        GeneralRagService service = new GeneralRagService(vectorService, deepSeekService,
                queryRewriteService, rerankService, faithfulnessService, 0.01);
        GeneralRagService.RagAnswer answer = service.ragChat("它挂了吗", 5, history);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(deepSeekService).chatWithSystem(promptCaptor.capture(), eq("它挂了吗"));
        String systemPrompt = promptCaptor.getValue();
        assertTrue(systemPrompt.indexOf("[1] 来源: b.md") < systemPrompt.indexOf("[2] 来源: a.md"));
        assertEquals("b.md", answer.sources().get(0).get("file_name"));
        assertEquals(verification, answer.verification());
    }
}
