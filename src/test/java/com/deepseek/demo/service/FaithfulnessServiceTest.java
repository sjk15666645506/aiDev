package com.deepseek.demo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FaithfulnessServiceTest {

    @Mock
    private ILlmService llmService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private List<Map<String, Object>> contexts() {
        return List.of(Map.of("text", "Qdrant 端口是 16333"));
    }

    @Test
    void shouldReturnNullWhenDisabledOrNoContexts() {
        FaithfulnessService disabled = new FaithfulnessService(llmService, objectMapper, false);
        assertNull(disabled.verify("问题", "回答", contexts()));

        FaithfulnessService enabled = new FaithfulnessService(llmService, objectMapper, true);
        assertNull(enabled.verify("问题", "回答", null));
        assertNull(enabled.verify("问题", "回答", List.of()));
        verifyNoInteractions(llmService);
    }

    @Test
    void shouldParseFaithfulnessFromLlmResponse() {
        FaithfulnessService service = new FaithfulnessService(llmService, objectMapper, true);
        when(llmService.chatWithSystem(anyString(), anyString()))
                .thenReturn("```json\n{\"faithfulness\":\"medium\",\"reason\":\"细节略有偏差\"}\n```");

        Map<String, Object> result = service.verify("问题", "回答", contexts());

        assertNotNull(result);
        assertEquals("MEDIUM", result.get("faithfulness"));
        assertEquals("细节略有偏差", result.get("reason"));
    }

    @Test
    void shouldReturnNullWhenResponseInvalid() {
        FaithfulnessService service = new FaithfulnessService(llmService, objectMapper, true);
        when(llmService.chatWithSystem(anyString(), anyString())).thenReturn("not json");
        assertNull(service.verify("问题", "回答", contexts()));

        when(llmService.chatWithSystem(anyString(), anyString()))
                .thenReturn("{\"faithfulness\":\"UNKNOWN\",\"reason\":\"x\"}");
        assertNull(service.verify("问题", "回答", contexts()));
    }

    @Test
    void shouldReturnNullWhenLlmThrows() {
        FaithfulnessService service = new FaithfulnessService(llmService, objectMapper, true);
        when(llmService.chatWithSystem(anyString(), anyString())).thenThrow(new RuntimeException("timeout"));

        assertNull(service.verify("问题", "回答", contexts()));
    }
}
