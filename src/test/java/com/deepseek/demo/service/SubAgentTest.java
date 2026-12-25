package com.deepseek.demo.service;

import com.deepseek.demo.annotation.ActionType;
import com.deepseek.demo.annotation.ToolDomain;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SubAgentTest {

    @Test
    void shouldRejectOutOfDomainToolCallBeforeNextModelRound() {
        ILlmService llm = mock(ILlmService.class);
        IToolRegistry registry = mock(IToolRegistry.class);
        ToolMeta query = new ToolMeta("query_task", "查询任务", List.of(), List.of(),
                ActionType.READ, ToolDomain.TASK_MANAGEMENT, List.of("task:read"), null, null);
        when(registry.getByDomain(ToolDomain.TASK_MANAGEMENT)).thenReturn(List.of(query));
        ToolExecutionRequest allowed = ToolExecutionRequest.builder().id("c1").name("query_task").arguments("{}").build();
        ToolExecutionRequest denied = ToolExecutionRequest.builder().id("c2").name("feishu_send_message").arguments("{}").build();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<List<ChatMessage>> secondRound = new AtomicReference<>();
        when(llm.chatWithTools(anyList(), anyList())).thenAnswer(inv -> {
            if (calls.getAndIncrement() == 0) {
                return ChatResponse.builder().aiMessage(AiMessage.from(List.of(allowed, denied))).build();
            }
            secondRound.set(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
        });
        when(registry.execute(any())).thenReturn("query-result");
        SubAgent subAgent = new SubAgent(llm, registry);

        assertEquals("done", subAgent.execute("查询工单", "TASK_MANAGEMENT"));

        verify(registry).execute(allowed);
        verify(registry, never()).execute(denied);
        List<ToolExecutionResultMessage> results = secondRound.get().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
        assertEquals(2, results.size());
        assertEquals("c1", results.get(0).id());
        assertEquals("c2", results.get(1).id());
        assertTrue(results.get(1).text().contains("领域内"));
    }
}
