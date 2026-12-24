package com.deepseek.demo.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QueryRewriteServiceTest {

    @Mock
    private ILlmService llmService;

    @Test
    void shouldReturnOriginalWhenDisabledOrNoHistory() {
        List<Map<String, String>> history = List.of(Map.of("role", "user", "content", "Qdrant 怎么部署"));
        QueryRewriteService disabled = new QueryRewriteService(llmService, false);
        assertEquals("它挂了吗", disabled.rewrite("它挂了吗", history));

        QueryRewriteService enabled = new QueryRewriteService(llmService, true);
        assertEquals("它挂了吗", enabled.rewrite("它挂了吗", null));
        assertEquals("它挂了吗", enabled.rewrite("它挂了吗", List.of()));
        verifyNoInteractions(llmService);
    }

    @Test
    void shouldRewriteWithOnlyRecentHistory() {
        QueryRewriteService service = new QueryRewriteService(llmService, true);
        List<Map<String, String>> history = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            history.add(Map.of("role", i % 2 == 0 ? "assistant" : "user", "content", "历史消息" + i));
        }
        when(llmService.chatWithSystem(anyString(), anyString())).thenReturn("  Qdrant 挂了怎么办  ");

        String result = service.rewrite("它挂了吗", history);

        assertEquals("Qdrant 挂了怎么办", result);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmService).chatWithSystem(anyString(), promptCaptor.capture());
        String prompt = promptCaptor.getValue();
        assertFalse(prompt.contains("历史消息1"));
        assertFalse(prompt.contains("历史消息2"));
        assertTrue(prompt.contains("助手: 历史消息4"));
        assertTrue(prompt.contains("最新问题: 它挂了吗"));
    }

    @Test
    void shouldFallBackWhenLlmReturnsBlankOrThrows() {
        QueryRewriteService service = new QueryRewriteService(llmService, true);
        List<Map<String, String>> history = List.of(Map.of("role", "user", "content", "前面的话"));
        when(llmService.chatWithSystem(anyString(), anyString())).thenReturn("  ");
        assertEquals("它挂了吗", service.rewrite("它挂了吗", history));

        when(llmService.chatWithSystem(anyString(), anyString())).thenThrow(new RuntimeException("timeout"));
        assertEquals("它挂了吗", service.rewrite("它挂了吗", history));
    }
}
