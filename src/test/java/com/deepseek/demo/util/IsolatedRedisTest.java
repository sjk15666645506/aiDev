package com.deepseek.demo.util;

import com.deepseek.demo.service.EmbeddingClient;
import com.deepseek.demo.service.MeiliSearchService;
import com.deepseek.demo.service.QdrantClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

@MockitoBean(types = {QdrantClient.class, EmbeddingClient.class, MeiliSearchService.class})
public abstract class IsolatedRedisTest {
    private static final int PORT = startRedis();

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> PORT);
        registry.add("spring.data.redis.database", () -> 0);
    }

    private static int startRedis() {
        try {
            int port;
            try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
                port = socket.getLocalPort();
            }
            Path directory = Files.createTempDirectory("aidev-test-redis-");
            Path log = directory.resolve("redis.log");
            Process process = new ProcessBuilder("redis-server", "--bind", "127.0.0.1",
                    "--port", String.valueOf(port), "--save", "", "--appendonly", "no",
                    "--dir", directory.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            Runnable stopRedis = () -> {
                process.destroy();
                try {
                    if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
                    Files.deleteIfExists(log);
                    Files.deleteIfExists(directory);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    throw new IllegalStateException("清理隔离 Redis 失败", e);
                }
            };
            try {
                // 异线程执行本类 lambda 会等待尚未结束的静态初始化。
                await().pollInSameThread().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).until(() -> {
                    if (!process.isAlive()) throw new IllegalStateException("隔离 Redis 启动失败: " + Files.readString(log));
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                        return true;
                    } catch (IOException e) {
                        return false;
                    }
                });
            } catch (RuntimeException e) {
                stopRedis.run();
                throw e;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(stopRedis, "test-redis-shutdown"));
            return port;
        } catch (IOException e) {
            throw new IllegalStateException("启动隔离测试 Redis 失败，请确认 redis-server 可用", e);
        }
    }
}
