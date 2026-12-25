package com.deepseek.demo.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import com.deepseek.demo.store.ConfirmationStore.ConfirmationState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ConfirmationStoreTest extends com.deepseek.demo.util.IsolatedRedisTest {

    @Autowired
    private ConfirmationStore store;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void tearDown() {
        Set<String> keys = redisTemplate.keys("confirmation:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void shouldCreatePlanConfirmation() {
        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("action", "createTask");
        step.put("params", "{\"title\":\"测试任务\"}");
        plan.add(step);

        String confirmationId = store.createPlanConfirmation("conv-1", plan);
        assertNotNull(confirmationId);

        ConfirmationState state = store.get(confirmationId);
        assertNotNull(state);
        assertEquals("conv-1", state.getConversationId());
        assertEquals("plan", state.getType());
        assertEquals(1, state.getPlanToolCalls().size());
        assertEquals("createTask", state.getPlanToolCalls().get(0).get("action"));
        assertFalse(state.isConsumed());
    }

    @Test
    void shouldCreateExecConfirmation() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("call_123")
                .name("createTask")
                .arguments("{\"title\":\"测试\"}")
                .build();
        List<ToolExecutionRequest> pendingRequests = Arrays.asList(request);

        String confirmationId = store.createExecConfirmation("conv-1", request, pendingRequests);
        assertNotNull(confirmationId);

        ConfirmationState state = store.get(confirmationId);
        assertNotNull(state);
        assertEquals("conv-1", state.getConversationId());
        assertEquals("exec", state.getType());
        assertEquals("createTask", state.getToolName());
        assertEquals("call_123", state.getToolCallId());
        assertEquals("{\"title\":\"测试\"}", state.getToolArguments());
        assertEquals(1, state.getPendingRequests(objectMapper).size());
        assertFalse(state.isConsumed());
    }

    @Test
    void shouldReturnNullForNonExistentConfirmation() {
        assertNull(store.get("non-existent"));
    }

    @Test
    void shouldConsumeConfirmation() {
        String confirmationId = store.createPlanConfirmation("conv-1",
                Arrays.asList(Collections.singletonMap("action", "test")));

        assertFalse(store.isConsumed(confirmationId));

        store.consume(confirmationId);
        assertTrue(store.isConsumed(confirmationId));
    }

    @Test
    void shouldReturnOnlyOneUnconsumedSnapshotAndPreserveTtl() {
        String id = store.createPlanConfirmation("conv", List.of(Map.of("tool", "query_task")));
        Long before = redisTemplate.getExpire("confirmation:" + id, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertFalse(store.consume(id).isConsumed());
        assertTrue(store.consume(id).isConsumed());
        Long after = redisTemplate.getExpire("confirmation:" + id, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertNotNull(before);
        assertNotNull(after);
        assertTrue(after > 0 && after <= before);
        redisTemplate.delete("confirmation:" + id);
        assertNull(store.consume(id));
    }

    @Test
    void shouldConsumeLocalFallbackOnlyOnceConcurrently() throws Exception {
        ConfirmationStore local = offlineStore();
        String id = local.createPlanConfirmation("conv", List.of(Map.of("tool", "query_task")));
        ConfirmationState snapshot = local.get(id);
        snapshot.setConsumed(true);
        assertFalse(local.get(id).isConsumed());
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
        try {
            var first = executor.submit(() -> {
                start.await(3, java.util.concurrent.TimeUnit.SECONDS);
                return local.consume(id);
            });
            var second = executor.submit(() -> {
                start.await(3, java.util.concurrent.TimeUnit.SECONDS);
                return local.consume(id);
            });
            List<ConfirmationState> states = List.of(first.get(3, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, states.stream().filter(s -> !s.isConsumed()).count());
            assertTrue(local.get(id).isConsumed());
        } finally {
            executor.shutdownNow();
        }
    }

    private ConfirmationStore offlineStore() {
        StringRedisTemplate offline = org.mockito.Mockito.mock(StringRedisTemplate.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        var operations = offline.opsForValue();
        var unavailable = new org.springframework.data.redis.RedisConnectionFailureException("offline");
        org.mockito.Mockito.when(operations.get(org.mockito.ArgumentMatchers.anyString())).thenThrow(unavailable);
        org.mockito.Mockito.doThrow(unavailable).when(operations).set(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(java.util.concurrent.TimeUnit.class));
        org.mockito.Mockito.when(offline.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<String>>any(),
                org.mockito.ArgumentMatchers.anyList())).thenThrow(unavailable);
        return new ConfirmationStore(offline, objectMapper, 20, 5);
    }

    @Test
    void shouldReturnFalseForIsConsumedOnNonExistent() {
        assertFalse(store.isConsumed("non-existent"));
    }

    @Test
    void shouldConsumeNonExistentConfirmationGracefully() {
        store.consume("non-existent");
    }

    @Test
    void shouldHandleMultipleConfirmations() {
        String planId = store.createPlanConfirmation("conv-1",
                Arrays.asList(Collections.singletonMap("action", "plan1")));
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("call_1").name("tool1").arguments("{}").build();
        String execId = store.createExecConfirmation("conv-1", req, new ArrayList<>());

        assertNotNull(store.get(planId));
        assertNotNull(store.get(execId));
        assertEquals("plan", store.get(planId).getType());
        assertEquals("exec", store.get(execId).getType());
    }

    @Test
    void shouldCreateExecConfirmationWithNullToolCall() {
        String confirmationId = store.createExecConfirmation("conv-1", null, new ArrayList<>());
        ConfirmationState state = store.get(confirmationId);
        assertNotNull(state);
        assertEquals("exec", state.getType());
        assertNull(state.getToolName());
        assertNull(state.getToolCallId());
        assertNull(state.getToolArguments());
    }

    @Test
    void shouldCreateExecConfirmationWithToolCallHavingNullFunction() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("call_456").name(null).arguments(null).build();
        String confirmationId = store.createExecConfirmation("conv-1", request, new ArrayList<>());

        ConfirmationState state = store.get(confirmationId);
        assertNotNull(state);
        assertEquals("exec", state.getType());
        assertNull(state.getToolName());
        assertNull(state.getToolArguments());
        assertEquals("call_456", state.getToolCallId());
    }
}
