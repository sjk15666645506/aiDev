package com.deepseek.demo.config;

import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
public class AppConfig {

    @Bean
    public RestTemplate restTemplate() {
        // 连接池：支持最多 32 并发连接、单路由 8 个
        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(32)
                .setMaxConnPerRoute(8)
                .build();

        var factory = new HttpComponentsClientHttpRequestFactory(
                HttpClientBuilder.create().setConnectionManager(cm).build());
        factory.setConnectTimeout(Duration.ofSeconds(5));   // 连接超时 5s
        factory.setReadTimeout(Duration.ofSeconds(120));     // 读取超时 120s（DeepSeek V4 Flash 回复可能较慢）

        return new RestTemplate(factory);
    }
}
