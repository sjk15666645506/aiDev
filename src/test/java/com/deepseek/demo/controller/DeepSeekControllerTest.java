package com.deepseek.demo.controller;

import com.deepseek.demo.service.ILlmService;
import com.deepseek.demo.service.GeneralRagService;
import com.deepseek.demo.service.VectorService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(DeepSeekController.class)
class DeepSeekControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ILlmService deepSeekService;

    @MockitoBean
    private GeneralRagService generalRagService;

    @MockitoBean
    private VectorService vectorService;

    @Test
    void chat_ShouldReturnReply_WhenMessageProvided() throws Exception {
        when(deepSeekService.chat("Hello")).thenReturn("Hi there!");

        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value("Hi there!"));
    }

    @Test
    void chat_ShouldReturnNullReply_WhenServiceReturnsNull() throws Exception {
        when(deepSeekService.chat("Hello")).thenReturn(null);

        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").isEmpty());
    }

    @Test
    void chatWithSystem_ShouldReturnReply_WhenSystemAndMessageProvided() throws Exception {
        when(deepSeekService.chatWithSystem("Be concise", "Tell me about Java"))
                .thenReturn("Java is a programming language.");

        mockMvc.perform(post("/api/chat/system")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"system\":\"Be concise\",\"message\":\"Tell me about Java\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value("Java is a programming language."));
    }

    @Test
    void chatWithSystem_ShouldReturnNullReply_WhenServiceReturnsNull() throws Exception {
        when(deepSeekService.chatWithSystem(anyString(), anyString())).thenReturn(null);

        mockMvc.perform(post("/api/chat/system")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"system\":\"Be concise\",\"message\":\"Tell me about Java\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").doesNotExist());
    }

    @Test
    void knowledgeChat_ShouldReturnReplyAndSources() throws Exception {
        when(generalRagService.ragChat("什么是 RAG", 5, null))
                .thenReturn(new GeneralRagService.RagAnswer(
                        "RAG 是检索增强生成", List.of(Map.of("index", 1, "file_name", "doc.md")), null, Map.of("status", "OK")));

        mockMvc.perform(post("/api/chat/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"什么是 RAG\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value("RAG 是检索增强生成"))
                .andExpect(jsonPath("$.sources[0].index").value(1))
                .andExpect(jsonPath("$.sources[0].file_name").value("doc.md"))
                .andExpect(jsonPath("$.verification").doesNotExist());
    }

    @Test
    void knowledgeChat_ShouldIncludeVerificationWhenPresent() throws Exception {
        when(generalRagService.ragChat("问题", 5, null))
                .thenReturn(new GeneralRagService.RagAnswer("回答", List.of(),
                        Map.of("faithfulness", "HIGH", "reason", "有依据"), Map.of("status", "OK")));

        mockMvc.perform(post("/api/chat/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"问题\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verification.faithfulness").value("HIGH"))
                .andExpect(jsonPath("$.verification.reason").value("有依据"));
    }

    @Test
    void knowledgeChat_ShouldPassHistoryToService() throws Exception {
        List<Map<String, String>> history = List.of(Map.of("role", "user", "content", "之前的问题"));
        when(generalRagService.ragChat(eq("它怎么配置"), eq(5), eq(history)))
                .thenReturn(new GeneralRagService.RagAnswer("回答", List.of(), null, Map.of("status", "OK")));

        mockMvc.perform(post("/api/chat/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"它怎么配置\",\"history\":[{\"role\":\"user\",\"content\":\"之前的问题\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value("回答"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void knowledgeChatStream_ShouldEmitSourcesFirstThenReply() throws Exception {
        List<Map<String, Object>> sources = List.of(Map.of("index", 1, "file_name", "doc.md"));
        doAnswer(inv -> {
            Consumer<List<Map<String, Object>>> onSources = inv.getArgument(3);
            Consumer<String> onContent = inv.getArgument(4);
            onSources.accept(sources);
            onContent.accept("OK😀");
            Consumer<Map<String, Object>> onMetadata = inv.getArgument(5);
            onMetadata.accept(Map.of("verification", Map.of("status", "VERIFIED", "faithfulness", "LOW", "reason", "无依据")));
            return null;
        }).when(generalRagService).ragChatStream(eq("什么是 RAG"), eq(5), isNull(), any(), any(), any());

        MvcResult async = mockMvc.perform(post("/api/chat/knowledge/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"什么是 RAG\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(async))
                .andExpect(status().isOk())
                .andReturn();

        String[] lines = result.getResponse().getContentAsString().split("\n");
        assertEquals(4, lines.length);
        assertTrue(lines[0].contains("\"sources\""));
        assertTrue(lines[0].contains("\"file_name\":\"doc.md\""));
        assertEquals("OK😀", new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines[1]).get("reply").asText());
        assertTrue(lines[2].contains("\"faithfulness\":\"LOW\""));
        assertEquals("{\"done\":true}", lines[3]);
    }

    @Test
    void knowledgeSearch_ShouldReturnPerHitMetadataWithoutMerging() throws Exception {
        when(vectorService.searchDocsWithFullContent("巴芒演义", 5)).thenReturn(new com.deepseek.demo.service.IVectorSearchService.SearchResultDTO(List.of(
                Map.of("file_name", "book.epub", "file_path", "book.epub", "location", "第 2 章",
                        "chunk_index", 5, "score", 0.031, "matched_text", "命中片段A", "text", "扩展上下文A"),
                Map.of("file_name", "book.epub", "file_path", "book.epub", "location", "第 8 章",
                        "chunk_index", 22, "score", 0.024, "matched_text", "命中片段B", "text", "扩展上下文B")), "OK", List.of()));

        mockMvc.perform(post("/api/chat/knowledge/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"巴芒演义\",\"limit\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(2))
                .andExpect(jsonPath("$.results[0].file_name").value("book.epub"))
                .andExpect(jsonPath("$.results[0].file_path").value("book.epub"))
                .andExpect(jsonPath("$.results[0].location").value("第 2 章"))
                .andExpect(jsonPath("$.results[0].chunk_index").value(5))
                .andExpect(jsonPath("$.results[0].score").value(0.031))
                .andExpect(jsonPath("$.results[0].text").value("命中片段A"))
                .andExpect(jsonPath("$.results[1].location").value("第 8 章"))
                .andExpect(jsonPath("$.results[1].text").value("命中片段B"));
    }
}
