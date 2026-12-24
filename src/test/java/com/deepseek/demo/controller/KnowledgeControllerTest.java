package com.deepseek.demo.controller;

import com.deepseek.demo.service.FileParser;
import com.deepseek.demo.service.IVectorSearchService;
import com.deepseek.demo.service.MeiliSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(KnowledgeController.class)
@Import(FileParser.class)
class KnowledgeControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private IVectorSearchService vectorService;
    @MockitoBean
    private MeiliSearchService meiliSearchService;

    @TempDir
    Path tempDir;

    @Test
    void shouldSplitLongParagraphAndDeleteOldChunksBeforeUpsert() throws Exception {
        Path doc = tempDir.resolve("long.md");
        Files.writeString(doc, "字".repeat(4000));
        String docPath = doc.toString();

        mockMvc.perform(post("/api/knowledge/ingest/doc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("path", docPath))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(4));

        InOrder order = inOrder(vectorService);
        order.verify(vectorService).deleteDoc(docPath);

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> indexCaptor = ArgumentCaptor.forClass(Integer.class);
        order.verify(vectorService, times(4))
                .upsertDoc(anyString(), textCaptor.capture(), eq(docPath),
                        indexCaptor.capture(), anyInt());

        List<String> texts = textCaptor.getAllValues();
        assertEquals(List.of(1500, 1500, 1500, 400), texts.stream().map(String::length).toList());
        assertEquals(List.of(0, 1, 2, 3), indexCaptor.getAllValues());
    }

    @Test
    void shouldKeepNormalParagraphsInSingleChunk() throws Exception {
        Path doc = tempDir.resolve("short.md");
        Files.writeString(doc, "段落一\n\n段落二");
        String docPath = doc.toString();

        mockMvc.perform(post("/api/knowledge/ingest/doc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("path", docPath))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(1));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(vectorService).upsertDoc(anyString(), textCaptor.capture(), eq(docPath), eq(0), eq(1));
        assertTrue(textCaptor.getValue().contains("段落一"));
        assertTrue(textCaptor.getValue().contains("段落二"));
    }
}
