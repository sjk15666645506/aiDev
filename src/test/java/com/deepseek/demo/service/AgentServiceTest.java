package com.deepseek.demo.service;

import com.deepseek.demo.annotation.ActionType;
import com.deepseek.demo.dto.AgentResponse;
import com.deepseek.demo.store.ConfirmationStore;
import com.deepseek.demo.store.ConversationStore;
import com.deepseek.demo.util.IsolatedRedisTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AgentServiceTest extends IsolatedRedisTest {

    @MockitoBean
    private ILlmService deepSeekService;

    @MockitoBean
    private ToolRegistry toolRegistry;

    @MockitoBean
    private VectorService vectorService;

    @Autowired
    private ConversationStore conversationStore;

    @MockitoSpyBean
    private ConfirmationStore confirmationStore;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentService agentService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Captor
    private ArgumentCaptor<List<ChatMessage>> messagesCaptor;

    @AfterEach
    void tearDown() {
        Set<String> convKeys = redisTemplate.keys("conversation:*");
        if (convKeys != null && !convKeys.isEmpty()) {
            redisTemplate.delete(convKeys);
        }
        Set<String> cnfKeys = redisTemplate.keys("confirmation:*");
        if (cnfKeys != null && !cnfKeys.isEmpty()) {
            redisTemplate.delete(cnfKeys);
        }
    }

    // ==================== chat() 方法测试 ====================

    @Test
    void chat_ShouldReturnDone_WhenNoToolCalls() {
        when(vectorService.searchDocsWithFullContent(anyString(), anyInt()))
                .thenReturn(new com.deepseek.demo.service.IVectorSearchService.SearchResultDTO(List.of(), "EMPTY", List.of()));

        AiMessage aiMessage = AiMessage.from("你好！有什么可以帮助你的吗？");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);

        AgentResponse result = agentService.chat("conv-1", "你好");

        assertEquals("done", result.getType());
        assertEquals("你好！有什么可以帮助你的吗？", result.getReply());
        assertNull(result.getConfirmationPoint());
        List<ChatMessage> saved = conversationStore.getMessages("conv-1");
        assertTrue(saved.get(saved.size() - 1) instanceof AiMessage);
        assertEquals(result.getReply(), ((AiMessage) saved.get(saved.size() - 1)).text());
    }

    @Test
    void chat_ShouldCreatePlanConfirmation_WhenToolCallsAndPlanNotConfirmed() {
        when(vectorService.searchDocsWithFullContent(anyString(), anyInt()))
                .thenReturn(new com.deepseek.demo.service.IVectorSearchService.SearchResultDTO(List.of(), "EMPTY", List.of()));

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("call_1")
                .name("query_task")
                .arguments("{\"assignee\":\"张三\"}")
                .build();
        AiMessage aiMessage = AiMessage.from(toolCall);
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);

        ToolMeta queryMeta = mock(ToolMeta.class);
        when(queryMeta.getAction()).thenReturn(ActionType.READ);
        when(toolRegistry.getTool("query_task")).thenReturn(queryMeta);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        AgentResponse result = agentService.chat("conv-2", "查一下张三的工单");

        assertEquals("confirmation", result.getType());
        assertNotNull(result.getConfirmationPoint());
        assertEquals("plan", result.getConfirmationPoint().getType());
        assertNotNull(result.getConfirmationPoint().getConfirmationId());
        assertEquals("conv-2", result.getConfirmationPoint().getConversationId());
        assertNotNull(result.getConfirmationPoint().getPlan());
        assertFalse(result.getConfirmationPoint().getPlan().isEmpty());

        assertEquals(1, result.getConfirmationPoint().getPlan().size());
        assertEquals("query_task", result.getConfirmationPoint().getPlan().get(0).get("tool"));
        assertEquals("READ", result.getConfirmationPoint().getPlan().get(0).get("action"));
    }

    @Test
    void chat_ShouldReturnError_WhenDeepSeekThrowsException() {
        when(vectorService.searchDocsWithFullContent(anyString(), anyInt()))
                .thenReturn(new com.deepseek.demo.service.IVectorSearchService.SearchResultDTO(List.of(), "EMPTY", List.of()));

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenThrow(new RuntimeException("API 调用失败"));

        AgentResponse result = agentService.chat("conv-3", "查一下");

        assertEquals("error", result.getType());
        assertTrue(result.getReply().contains("大脑暂时离线"));
    }

    // ==================== confirm() 方法测试 ====================

    @Test
    void confirm_ShouldReturnError_WhenConfirmationNotFound() {
        AgentResponse result = agentService.confirm("conv-1", "nonexistent-id", true, null);

        assertEquals("error", result.getType());
        assertTrue(result.getReply().contains("无效或已过期"));
    }

    @Test
    void confirm_ShouldReturnError_WhenConfirmationAlreadyConsumed() {
        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("tool", "query_task");
        step.put("action", "READ");
        plan.add(step);

        String confirmationId = confirmationStore.createPlanConfirmation("conv-1", plan);

        confirmationStore.consume(confirmationId);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, true, null);

        assertEquals("error", result.getType());
        assertTrue(result.getReply().contains("请勿重复确认"));
    }

    @Test
    void confirm_ShouldRejectPlan_WithoutFeedback() {
        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("tool", "create_task");
        step.put("action", "WRITE");
        plan.add(step);

        String confirmationId = confirmationStore.createPlanConfirmation("conv-1", plan);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("帮我创建一个任务"));
        messages.add(AiMessage.from(
                ToolExecutionRequest.builder().id("call_1").name("create_task").arguments("{}").build()));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, false, null);

        assertEquals("done", result.getType());
        assertEquals("操作计划已被用户取消", result.getReply());

        assertNull(conversationStore.getApprovedPlan("conv-1"));
    }

    @Test
    void confirm_ShouldAdjustPlan_WhenPlanRejectedWithFeedback() {
        AiMessage aiMessage = AiMessage.from("好的，已调整方案。");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("tool", "create_task");
        step.put("action", "WRITE");
        plan.add(step);

        String confirmationId = confirmationStore.createPlanConfirmation("conv-1", plan);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("帮我创建一个任务"));
        messages.add(AiMessage.from(
                ToolExecutionRequest.builder().id("call_1").name("create_task").arguments("{}").build()));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, false, "改为创建两个任务");

        assertEquals("done", result.getType());
        assertNotNull(result.getReply());
    }

    @Test
    void confirm_ShouldApprovePlan_WithoutFeedback() {
        ToolMeta read = mock(ToolMeta.class);
        when(read.getAction()).thenReturn(ActionType.READ);
        when(toolRegistry.getTool("query_task")).thenReturn(read);
        when(toolRegistry.execute(any())).thenReturn("查询结果");
        AiMessage aiMessage = AiMessage.from("开始执行计划。");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("tool", "query_task");
        step.put("action", "READ");
        plan.add(step);

        String confirmationId = confirmationStore.createPlanConfirmation("conv-1", plan);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("查一下工单"));
        messages.add(AiMessage.from(
                ToolExecutionRequest.builder().id("call_1").name("query_task").arguments("{}").build()));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, true, null);

        assertEquals("done", result.getType());

        assertTrue(conversationStore.getPlanConfirmed("conv-1"));
        assertNotNull(conversationStore.getApprovedPlan("conv-1"));
    }

    @Test
    void confirm_ShouldApprovePlan_WithFeedback() {
        AiMessage aiMessage = AiMessage.from("好的，已调整。");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        List<Map<String, Object>> plan = new ArrayList<>();
        Map<String, Object> step = new HashMap<>();
        step.put("tool", "query_task");
        step.put("action", "READ");
        plan.add(step);

        String confirmationId = confirmationStore.createPlanConfirmation("conv-1", plan);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("查一下工单"));
        messages.add(AiMessage.from(
                ToolExecutionRequest.builder().id("call_1").name("query_task").arguments("{}").build()));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, true, "只查张三的");

        assertEquals("done", result.getType());
    }

    @Test
    void confirm_ShouldRejectExec_WithoutFeedback() {
        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("call_1").name("create_task").arguments("{\"title\":\"测试\"}").build();
        String confirmationId = confirmationStore.createExecConfirmation("conv-1", toolCall, new ArrayList<>());

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("创建任务"));
        messages.add(AiMessage.from(toolCall));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, false, null);

        assertEquals("done", result.getType());
        assertEquals("操作已被用户取消", result.getReply());
    }

    @Test
    void confirm_ShouldRejectConversationMismatchWithoutConsuming() {
        ToolExecutionRequest call = ToolExecutionRequest.builder()
                .id("owner-call").name("create_task").arguments("{\"title\":\"A\"}").build();
        String id = confirmationStore.createExecConfirmation("owner-conv", call, List.of());
        conversationStore.saveMessages("owner-conv", new ArrayList<>(List.of(
                UserMessage.from("创建任务"), AiMessage.from(call))));
        when(toolRegistry.execute(call)).thenReturn("created");
        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("done")).build());

        AgentResponse rejected = agentService.confirm("other-conv", id, true, null);

        assertEquals("error", rejected.getType());
        verify(toolRegistry, never()).execute(any());
        assertFalse(confirmationStore.get(id).isConsumed());

        AgentResponse accepted = agentService.confirm("owner-conv", id, true, null);
        assertEquals("done", accepted.getType());
        verify(toolRegistry).execute(call);
    }

    @Test
    void confirm_ShouldExecuteTool_WhenExecConfirmedWithoutFeedback() {
        AiMessage aiMessage = AiMessage.from("任务已创建。");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        when(toolRegistry.execute(any(ToolExecutionRequest.class)))
                .thenReturn("任务创建成功");

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("call_1").name("create_task").arguments("{\"title\":\"测试任务\"}").build();
        String confirmationId = confirmationStore.createExecConfirmation("conv-1", toolCall, new ArrayList<>());

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("创建任务"));
        messages.add(AiMessage.from(toolCall));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, true, null);

        assertEquals("done", result.getType());
        verify(toolRegistry, times(1)).execute(any(ToolExecutionRequest.class));
    }

    @Test
    void confirm_ShouldAdjustExec_WhenExecConfirmedWithFeedback() {
        AiMessage aiMessage = AiMessage.from("已调整参数。");
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("call_1").name("create_task").arguments("{\"title\":\"测试\"}").build();
        ToolExecutionRequest pendingCall = ToolExecutionRequest.builder()
                .id("call_2").name("send_notification").arguments("{\"msg\":\"done\"}").build();
        String confirmationId = confirmationStore.createExecConfirmation(
                "conv-1", toolCall, List.of(pendingCall));

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("你是一个助手"));
        messages.add(UserMessage.from("创建任务并通知"));
        messages.add(new AiMessage(
                "我需要创建任务并发送通知。",
                List.of(toolCall, pendingCall)));
        conversationStore.saveMessages("conv-1", messages);

        AgentResponse result = agentService.confirm("conv-1", confirmationId, true, "标题改为'紧急任务'");

        assertEquals("done", result.getType());
    }

    @Test
    void shouldConfirmPendingWritesBeforeCallingModelAgain() {
        String conversationId = "pending-writes";
        ToolExecutionRequest first = ToolExecutionRequest.builder().id("first").name("create_task")
                .arguments("{\"title\":\"A\"}").build();
        ToolExecutionRequest second = ToolExecutionRequest.builder().id("second").name("create_task")
                .arguments("{\"title\":\"B\"}").build();
        prepareWriteCalls(conversationId, List.of(first, second));

        AgentResponse start = agentService.chat(conversationId, "创建任务A和B");
        AgentResponse next = agentService.confirm(conversationId,
                start.getConfirmationPoint().getConfirmationId(), true, null);

        assertEquals("confirmation", next.getType());
        assertEquals("B", next.getConfirmationPoint().getArgs().get("title"));
        verify(deepSeekService, times(1)).chatWithTools(anyList(), anyList());
        verify(toolRegistry).execute(first);
        verify(toolRegistry, never()).execute(second);

        AgentResponse done = agentService.confirm(conversationId,
                next.getConfirmationPoint().getConfirmationId(), true, null);
        assertEquals("done", done.getType());
        verify(toolRegistry).execute(second);
        verify(deepSeekService, times(2)).chatWithTools(anyList(), anyList());
        assertCompleteToolHistory(conversationStore.getMessages(conversationId));
    }

    @Test
    void shouldCloseToolCallsWhenPlanIsCanceled() {
        ToolExecutionRequest call = ToolExecutionRequest.builder().id("cancel-plan").name("create_task").arguments("{}").build();
        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(call)).build());
        ToolMeta write = mock(ToolMeta.class);
        when(write.getAction()).thenReturn(ActionType.WRITE);
        when(toolRegistry.getTool("create_task")).thenReturn(write);
        AgentResponse plan = agentService.chat("cancel-plan", "创建任务");

        AgentResponse canceled = agentService.confirm("cancel-plan",
                plan.getConfirmationPoint().getConfirmationId(), false, null);

        assertEquals("done", canceled.getType());
        assertCompleteToolHistory(conversationStore.getMessages("cancel-plan"));
        verify(toolRegistry, never()).execute(any());
    }

    @Test
    void shouldKeepCompletedToolResultsWhenAdjustingPendingWrite() {
        ToolExecutionRequest first = ToolExecutionRequest.builder().id("completed").name("create_task").arguments("{\"title\":\"A\"}").build();
        ToolExecutionRequest second = ToolExecutionRequest.builder().id("adjusted").name("create_task").arguments("{\"title\":\"B\"}").build();
        prepareWriteCalls("adjust-pending", List.of(first, second));
        AgentResponse start = agentService.chat("adjust-pending", "创建任务A和B");
        AgentResponse next = agentService.confirm("adjust-pending", start.getConfirmationPoint().getConfirmationId(), true, null);
        assertEquals("confirmation", next.getType());

        AgentResponse adjusted = agentService.confirm("adjust-pending",
                next.getConfirmationPoint().getConfirmationId(), false, "B改成C");

        assertEquals("done", adjusted.getType());
        assertCompleteToolHistory(conversationStore.getMessages("adjust-pending"));
        verify(toolRegistry).execute(first);
        verify(toolRegistry, never()).execute(second);
    }

    @Test
    void shouldPairSkippedToolCallBeforeContinuing() {
        ToolExecutionRequest unknown = ToolExecutionRequest.builder().id("unknown").name("missing").arguments("{}").build();
        ToolExecutionRequest query = ToolExecutionRequest.builder().id("query").name("query_task").arguments("{}").build();
        conversationStore.setPlanConfirmed("skip-tool", true);
        when(toolRegistry.getTool("missing")).thenThrow(new IllegalArgumentException("missing"));
        ToolMeta read = mock(ToolMeta.class);
        when(read.getAction()).thenReturn(ActionType.READ);
        when(toolRegistry.getTool("query_task")).thenReturn(read);
        when(toolRegistry.execute(query)).thenReturn("result");
        AtomicInteger calls = new AtomicInteger();
        when(deepSeekService.chatWithTools(anyList(), anyList())).thenAnswer(inv -> {
            if (calls.getAndIncrement() == 0) return ChatResponse.builder().aiMessage(AiMessage.from(List.of(unknown, query))).build();
            assertCompleteToolHistory(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
        });

        assertEquals("done", agentService.chat("skip-tool", "查询工单").getType());
        assertCompleteToolHistory(conversationStore.getMessages("skip-tool"));
    }

    @Test
    void shouldExecuteConcurrentConfirmationOnlyOnce() throws Exception {
        ToolExecutionRequest call = ToolExecutionRequest.builder().id("concurrent").name("create_task").arguments("{}").build();
        String id = confirmationStore.createExecConfirmation("concurrent", call, List.of());
        conversationStore.saveMessages("concurrent", new ArrayList<>(List.of(UserMessage.from("创建任务"), AiMessage.from(call))));
        when(toolRegistry.execute(call)).thenReturn("created");
        when(deepSeekService.chatWithTools(anyList(), anyList())).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("done")).build());
        CyclicBarrier gate = new CyclicBarrier(2);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(inv -> {
            Object state = inv.callRealMethod();
            if (reads.incrementAndGet() <= 2) gate.await(3, TimeUnit.SECONDS);
            return state;
        }).when(confirmationStore).get(id);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                gate.await(3, TimeUnit.SECONDS);
                return agentService.confirm("concurrent", id, true, null);
            });
            var second = executor.submit(() -> {
                gate.await(3, TimeUnit.SECONDS);
                return agentService.confirm("concurrent", id, true, null);
            });
            List<String> types = List.of(first.get(5, TimeUnit.SECONDS).getType(),
                    second.get(5, TimeUnit.SECONDS).getType());
            assertEquals(1, types.stream().filter("done"::equals).count());
            assertEquals(1, types.stream().filter("error"::equals).count());
            verify(toolRegistry, times(1)).execute(call);
        } finally {
            executor.shutdownNow();
        }
    }

    private void prepareWriteCalls(String conversationId, List<ToolExecutionRequest> requests) {
        conversationStore.setPlanConfirmed(conversationId, true);
        ToolMeta write = mock(ToolMeta.class);
        when(write.getName()).thenReturn("create_task");
        when(write.getAction()).thenReturn(ActionType.WRITE);
        when(toolRegistry.getTool("create_task")).thenReturn(write);
        when(toolRegistry.execute(any())).thenReturn("created");
        when(deepSeekService.chatWithTools(anyList(), anyList())).thenReturn(
                ChatResponse.builder().aiMessage(AiMessage.from(requests)).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("done")).build());
    }

    private void assertCompleteToolHistory(List<ChatMessage> messages) {
        Set<String> pending = new HashSet<>();
        for (ChatMessage message : messages) {
            if (message instanceof ToolExecutionResultMessage result) {
                assertTrue(pending.remove(result.id()), "工具结果必须对应唯一的待处理调用");
            } else {
                assertTrue(pending.isEmpty(), "工具调用必须在下一条非工具消息前全部配对");
                if (message instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
                    for (ToolExecutionRequest request : ai.toolExecutionRequests()) assertTrue(pending.add(request.id()));
                }
            }
        }
        assertTrue(pending.isEmpty(), "不能遗留未配对工具调用");
    }

    // ==================== agentLoop 极限条件测试 ====================

    @Test
    void agentLoop_ShouldReturnTimeout_WhenMaxIterationsReached() {
        when(vectorService.searchDocsWithFullContent(anyString(), anyInt()))
                .thenReturn(new com.deepseek.demo.service.IVectorSearchService.SearchResultDTO(List.of(), "EMPTY", List.of()));

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("call_1").name("query_task").arguments("{\"assignee\":\"张三\"}").build();
        AiMessage aiMessage = AiMessage.from(toolCall);
        ChatResponse response = ChatResponse.builder().aiMessage(aiMessage).build();

        when(deepSeekService.chatWithTools(anyList(), anyList()))
                .thenReturn(response);
        when(toolRegistry.toToolSpecifications()).thenReturn(new ArrayList<>());
        when(toolRegistry.toToolSpecifications(anyList())).thenReturn(new ArrayList<>());

        conversationStore.setPlanConfirmed("conv-1", true);

        List<Map<String, Object>> approvedPlan = new ArrayList<>();
        Map<String, Object> planItem = new HashMap<>();
        planItem.put("tool", "query_task");
        approvedPlan.add(planItem);
        conversationStore.setApprovedPlan("conv-1", approvedPlan);

        ToolMeta readMeta = mock(ToolMeta.class);
        when(readMeta.getAction()).thenReturn(ActionType.READ);
        when(toolRegistry.getTool("query_task")).thenReturn(readMeta);

        when(toolRegistry.execute(any(ToolExecutionRequest.class))).thenReturn("查询结果：...");

        AgentResponse result = agentService.chat("conv-1", "查工单");

        assertEquals("done", result.getType());
        assertTrue(result.getReply().contains("无法在当前轮次内完成"));
    }
}
