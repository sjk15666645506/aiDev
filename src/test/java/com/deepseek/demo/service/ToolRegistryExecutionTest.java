package com.deepseek.demo.service;

import com.deepseek.demo.annotation.ActionType;
import com.deepseek.demo.annotation.Tool;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextRefreshedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolRegistryExecutionTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private ToolRegistry registry;

    public static class SlowTools {
        final AtomicInteger writeCalls = new AtomicInteger();
        final AtomicInteger readCalls = new AtomicInteger();
        final AtomicBoolean writeInterrupted = new AtomicBoolean();
        volatile CountDownLatch gate;
        volatile long sleepMillis = 1300;

        @Tool(name = "slow_write", description = "慢写工具", action = ActionType.WRITE)
        public String slowWrite() throws InterruptedException {
            writeCalls.incrementAndGet();
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                writeInterrupted.set(true);
                throw e;
            }
            return "written";
        }

        @Tool(name = "slow_read", description = "慢读工具", action = ActionType.READ)
        public String slowRead() throws InterruptedException {
            readCalls.incrementAndGet();
            CountDownLatch currentGate = gate;
            if (currentGate != null) currentGate.await();
            else Thread.sleep(sleepMillis);
            return "read";
        }
    }

    @AfterEach
    void shutdown() {
        if (registry != null) registry.shutdown();
    }

    private ToolRegistry createRegistry(int timeoutSeconds, int maxRetries, SlowTools tools) {
        registry = new ToolRegistry("", mapper, timeoutSeconds, maxRetries, 0);
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBeanDefinitionNames()).thenReturn(new String[]{"slowTools"});
        when(context.getBean("slowTools")).thenReturn(tools);
        registry.setApplicationContext(context);
        registry.onApplicationEvent(mock(ContextRefreshedEvent.class));
        return registry;
    }

    private ToolExecutionRequest request(String tool) {
        return ToolExecutionRequest.builder().id("call").name(tool).arguments("{}").build();
    }

    @Test
    void writeToolShouldNotRetryAfterTimeoutAndShouldCancelRunningCall() {
        SlowTools tools = new SlowTools();
        ToolRegistry toolRegistry = createRegistry(1, 2, tools);

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> toolRegistry.execute(request("slow_write")));

        assertTrue(error.getMessage().contains("超时"));
        assertEquals(1, tools.writeCalls.get());
        await().atMost(java.time.Duration.ofSeconds(2)).untilTrue(tools.writeInterrupted);
    }

    @Test
    void readToolShouldRetryAfterTimeout() {
        SlowTools tools = new SlowTools();
        ToolRegistry toolRegistry = createRegistry(1, 1, tools);

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> toolRegistry.execute(request("slow_read")));

        assertTrue(error.getMessage().contains("已重试1次"));
        assertEquals(2, tools.readCalls.get());
    }

    @Test
    void saturationShouldRejectNewTasksInsteadOfGrowingThreadsUnbounded() throws Exception {
        SlowTools tools = new SlowTools();
        CountDownLatch gate = new CountDownLatch(1);
        tools.gate = gate;
        ToolRegistry toolRegistry = createRegistry(5, 0, tools);
        CountDownLatch busy = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int i = 0; i < 16 + 64 + 1; i++) {
                futures.add(callers.submit(() -> {
                    try {
                        return toolRegistry.execute(request("slow_read"));
                    } catch (RuntimeException e) {
                        if (e.getMessage().contains("繁忙")) busy.countDown();
                        throw e;
                    }
                }));
            }
            assertTrue(busy.await(3, TimeUnit.SECONDS));
            gate.countDown();
            long succeeded = 0;
            for (Future<String> future : futures) {
                try {
                    assertEquals("read", future.get(5, TimeUnit.SECONDS));
                    succeeded++;
                } catch (ExecutionException e) {
                    assertTrue(e.getCause().getMessage().contains("繁忙"));
                }
            }
            assertEquals(80, succeeded);
        } finally {
            gate.countDown();
            callers.shutdownNow();
        }
    }
}
