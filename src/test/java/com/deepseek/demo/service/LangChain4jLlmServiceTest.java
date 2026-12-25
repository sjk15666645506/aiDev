package com.deepseek.demo.service;

import com.deepseek.demo.store.LocalCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LangChain4jLlmServiceTest {

    @AfterEach
    void clearContext() {
        LlmContext.clear();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void shouldReplayReasoningContentForSameConversationFromBoundedCache() throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        ResponseEntity<Map> response = ResponseEntity.ok(Map.of("choices", List.of(Map.of(
                "message", Map.of("content", "回答", "reasoning_content", "推理A"),
                "finish_reason", "stop"))));
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(response);
        LangChain4jLlmService service = new LangChain4jLlmService("key", "http://localhost", "model",
                restTemplate, new ObjectMapper());
        LlmContext.setConversationId("conv-reasoning");

        service.chatWithTools(List.of(UserMessage.from("第一问")), List.of());
        service.chatWithTools(List.of(UserMessage.from("第一问"), AiMessage.from("第一答"), UserMessage.from("第二问")), List.of());

        ArgumentCaptor<HttpEntity<Map<String, Object>>> captor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate, times(2)).exchange(anyString(), eq(HttpMethod.POST), captor.capture(), eq(Map.class));
        Map<String, Object> secondBody = captor.getAllValues().get(1).getBody();
        List<Map<String, Object>> messages = (List<Map<String, Object>>) secondBody.get("messages");
        assertEquals("推理A", messages.get(1).get("reasoning_content"));
        Field cacheField = LangChain4jLlmService.class.getDeclaredField("reasoningContentCache");
        cacheField.setAccessible(true);
        assertTrue(cacheField.get(service) instanceof LocalCache);
    }
}
