package com.deepseek.demo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QdrantClientTest {

    @Mock
    private RestTemplate restTemplate;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void repairCollectionVectorsShouldFollowNextOffsetAndDeleteAbnormalPoints() throws Exception {
        QdrantClient client = new QdrantClient(restTemplate, "127.0.0.1", 1, 1, "docs", 768);
        String goodVector = mapper.writeValueAsString(Collections.nCopies(768, 0.0));
        String pageOne = "{\"result\":{\"points\":[{\"id\":\"good\",\"vector\":" + goodVector
                + "}],\"next_page_offset\":\"page-2\"}}";
        String pageTwo = "{\"result\":{\"points\":[{\"id\":\"bad\",\"vector\":[0.1,0.2]}],\"next_page_offset\":null}}";
        List<Map<String, Object>> scrolls = new ArrayList<>();
        List<Map<String, Object>> deletes = new ArrayList<>();
        when(restTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(JsonNode.class))).thenAnswer(inv -> {
            String url = inv.getArgument(0);
            Map<String, Object> body = (Map<String, Object>) ((HttpEntity<?>) inv.getArgument(1)).getBody();
            if (url.endsWith("/points/delete")) {
                deletes.add(body);
                return ResponseEntity.ok(mapper.readTree("{}"));
            }
            scrolls.add(body);
            return ResponseEntity.ok(mapper.readTree(scrolls.size() == 1 ? pageOne : pageTwo));
        });

        client.repairCollectionVectors();

        assertEquals(2, scrolls.size());
        assertNull(scrolls.get(0).get("offset"));
        assertEquals("page-2", ((JsonNode) scrolls.get(1).get("offset")).asText());
        assertEquals(1, deletes.size());
        assertEquals(List.of("bad"), deletes.get(0).get("points"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void createCollectionShouldUseConfiguredEmbedDim() throws Exception {
        QdrantClient client = new QdrantClient(restTemplate, "127.0.0.1", 1, 1, "docs", 1024);
        ArgumentCaptor<HttpEntity> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(anyString(), eq(HttpMethod.PUT), entityCaptor.capture(), eq(JsonNode.class)))
                .thenReturn(ResponseEntity.ok(mapper.readTree("{}")));

        client.createCollection("docs");

        Map<String, Object> body = (Map<String, Object>) entityCaptor.getValue().getBody();
        Map<String, Object> vectors = (Map<String, Object>) body.get("vectors");
        assertEquals(1024, vectors.get("size"));
    }
}
