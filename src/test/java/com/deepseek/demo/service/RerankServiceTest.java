package com.deepseek.demo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RerankServiceTest {

    @Mock
    private ILlmService llmService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private List<Map<String, Object>> candidates() {
        Map<String, Object> c1 = new HashMap<>();
        c1.put("id", "c1");
        c1.put("text", "片段一");
        Map<String, Object> c2 = new HashMap<>();
        c2.put("id", "c2");
        c2.put("text", "片段二");
        Map<String, Object> c3 = new HashMap<>();
        c3.put("id", "c3");
        c3.put("text", "片段三");
        return List.of(c1, c2, c3);
    }

    @Test
    void shouldPassThroughWhenDisabledOrSingleCandidate() {
        List<Map<String, Object>> cs = candidates();
        RerankService disabled = new RerankService(llmService, objectMapper, false, 10, 800);
        assertEquals(cs, disabled.rerank("问题", cs, 5));

        RerankService enabled = new RerankService(llmService, objectMapper, true, 10, 800);
        List<Map<String, Object>> single = List.of(cs.get(0));
        assertEquals(single, enabled.rerank("问题", single, 5));
        verifyNoInteractions(llmService);
    }

    @Test
    void shouldReorderByLlmScoresAndApplyLimit() {
        RerankService service = new RerankService(llmService, objectMapper, true, 10, 800);
        when(llmService.chatWithSystem(anyString(), contains("[1] 片段一")))
                .thenReturn("```json\n[{\"index\":3,\"score\":9.5},{\"index\":1,\"score\":4},{\"index\":2,\"score\":7}]\n```");

        List<Map<String, Object>> result = service.rerank("问题", candidates(), 2);

        assertEquals(2, result.size());
        assertEquals("c3", result.get(0).get("id"));
        assertEquals("c2", result.get(1).get("id"));
    }

    @Test
    void shouldTruncateLongCandidateTextInPrompt() {
        RerankService service = new RerankService(llmService, objectMapper, true, 10, 800);
        String longText = "长".repeat(1000);
        Map<String, Object> c1 = new HashMap<>();
        c1.put("id", "c1");
        c1.put("text", longText);
        Map<String, Object> c2 = new HashMap<>();
        c2.put("id", "c2");
        c2.put("text", "短文本");
        when(llmService.chatWithSystem(anyString(), anyString()))
                .thenReturn("[{\"index\":1,\"score\":5},{\"index\":2,\"score\":3}]");

        service.rerank("问题", List.of(c1, c2), 5);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmService).chatWithSystem(anyString(), promptCaptor.capture());
        assertTrue(promptCaptor.getValue().contains("长".repeat(800) + "..."));
    }

    @Test
    void shouldPreferMatchedTextOverExpandedText() {
        RerankService service = new RerankService(llmService, objectMapper, true, 10, 800);
        Map<String, Object> c1 = new HashMap<>();
        c1.put("id", "c1");
        c1.put("matched_text", "命中原文");
        c1.put("text", "扩展上下文（前缀很长）");
        Map<String, Object> c2 = new HashMap<>();
        c2.put("id", "c2");
        c2.put("text", "无原文回退");
        when(llmService.chatWithSystem(anyString(), anyString()))
                .thenReturn("[{\"index\":1,\"score\":5},{\"index\":2,\"score\":3}]");

        service.rerank("问题", List.of(c1, c2), 5);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmService).chatWithSystem(anyString(), promptCaptor.capture());
        String prompt = promptCaptor.getValue();
        assertTrue(prompt.contains("[1] 命中原文"));
        assertFalse(prompt.contains("扩展上下文"));
        assertTrue(prompt.contains("[2] 无原文回退"));
    }

    @Test
    void shouldAttachRerankScoreOnlyToScoredCandidates() {
        RerankService service = new RerankService(llmService, objectMapper, true, 10, 800);
        when(llmService.chatWithSystem(anyString(), anyString()))
                .thenReturn("[{\"index\":3,\"score\":9.5},{\"index\":1,\"score\":0}]");

        List<Map<String, Object>> result = service.rerank("问题", candidates(), 3);

        assertEquals(3, result.size());
        assertEquals("c3", result.get(0).get("id"));
        assertEquals(9.5, ((Number) result.get(0).get("rerank_score")).doubleValue());
        assertEquals("c1", result.get(1).get("id"));
        assertEquals(0.0, ((Number) result.get(1).get("rerank_score")).doubleValue());
        assertEquals("c2", result.get(2).get("id"));
        assertFalse(result.get(2).containsKey("rerank_score"));
    }

    @Test
    void shouldKeepOriginalOrderWhenResponseUnparseableOrException() {
        RerankService service = new RerankService(llmService, objectMapper, true, 10, 800);
        List<Map<String, Object>> cs = candidates();
        when(llmService.chatWithSystem(anyString(), anyString())).thenReturn("not json");
        assertEquals(cs, service.rerank("问题", cs, 5));

        when(llmService.chatWithSystem(anyString(), anyString())).thenThrow(new RuntimeException("timeout"));
        assertEquals(cs, service.rerank("问题", cs, 5));
    }
}
