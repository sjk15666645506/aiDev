package com.deepseek.demo.controller;

import com.deepseek.demo.service.KnowledgeIngestionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(KnowledgeController.class)
class KnowledgeControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private KnowledgeIngestionService ingestion;

    @Test void uploadReturnsTaskInsteadOfClaimingCompletion() throws Exception {
        when(ingestion.submitFile(any(), isNull(), isNull())).thenReturn(Map.of("taskId", "task", "status", "QUEUED"));
        mvc.perform(multipart("/api/knowledge/ingest/upload").file(new MockMultipartFile("file", "a.md", "text/plain", "test".getBytes())))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("QUEUED"));
    }
    @Test void replacementPassesExplicitIdentity() throws Exception {
        when(ingestion.submitFile(any(), eq("target"), isNull())).thenReturn(Map.of("docId", "target"));
        mvc.perform(multipart("/api/knowledge/ingest/upload").file(new MockMultipartFile("file", "a.md", "text/plain", "test".getBytes())).param("docId", "target"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.docId").value("target"));
    }
    @Test void taskCanBeQueried() throws Exception {
        when(ingestion.task("task")).thenReturn(Map.of("status", "FAILED", "error", "保留原文档"));
        mvc.perform(get("/api/knowledge/ingest/tasks/task")).andExpect(jsonPath("$.status").value("FAILED"));
    }
    @Test void listUsesDocumentIdentity() throws Exception {
        when(ingestion.documents()).thenReturn(List.of(Map.of("docId", "id", "fileName", "a.md", "chunks", 2)));
        mvc.perform(get("/api/knowledge/docs")).andExpect(jsonPath("$.documents[0].docId").value("id"));
    }
    @Test void deleteReportsPendingCleanup() throws Exception {
        when(ingestion.delete("id")).thenReturn(Map.of("deleted", "id", "cleanupPending", true));
        mvc.perform(post("/api/knowledge/docs/delete").contentType(MediaType.APPLICATION_JSON).content("{\"docId\":\"id\"}"))
                .andExpect(jsonPath("$.cleanupPending").value(true));
    }
    @Test void textInputRejectsWrongSections() throws Exception {
        mvc.perform(post("/api/knowledge/ingest/text").contentType(MediaType.APPLICATION_JSON).content("{\"fileName\":\"a\",\"filePath\":\"a\",\"fileType\":\".md\",\"fileHash\":\"" + "a".repeat(64) + "\",\"sections\":[{\"text\":42}]}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(ingestion);
    }
    @Test void textInputUsesUnifiedIngestion() throws Exception {
        when(ingestion.submitText(anyMap(), isNull())).thenReturn(Map.of("status", "QUEUED"));
        mvc.perform(post("/api/knowledge/ingest/text").contentType(MediaType.APPLICATION_JSON).content("{\"fileName\":\"a\",\"filePath\":\"a\",\"fileType\":\".md\",\"fileHash\":\"" + "a".repeat(64) + "\",\"sections\":[{\"text\":\"正文\"}]}"))
                .andExpect(status().isAccepted());
    }
}
