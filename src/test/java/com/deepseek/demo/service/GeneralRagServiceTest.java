package com.deepseek.demo.service;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GeneralRagServiceTest {
    IVectorSearchService vectors = mock(IVectorSearchService.class);
    ILlmService llm = mock(ILlmService.class);
    QueryRewriteService rewrite = mock(QueryRewriteService.class);
    RerankService rerank = mock(RerankService.class);
    FaithfulnessService faith = mock(FaithfulnessService.class);

    GeneralRagService service(String status, List<Map<String, Object>> contexts) {
        when(rewrite.rewrite(anyString(), any())).thenReturn("独立问题");
        when(vectors.searchDocsWithFullContent("独立问题", 5)).thenReturn(new IVectorSearchService.SearchResultDTO(contexts, status, List.of()));
        when(rerank.rerank(anyString(), anyList(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        return new GeneralRagService(vectors, llm, rewrite, rerank, faith, .01);
    }
    Map<String, Object> context(double score) { return Map.of("file_name", "a.md", "text", "参考正文", "score", score, "chunk_index", 1); }

    @Test void filtersLowScoresAndSavesExactSourceText() {
        when(llm.chatWithSystem(anyString(), eq("问题"))).thenReturn("回答");
        when(faith.verify(anyString(), anyString(), anyList())).thenReturn(null);
        var answer = service("OK", List.of(context(.005), context(.02))).ragChat("问题", 5, null);
        assertEquals(1, answer.sources().size());
        assertEquals("参考正文", answer.sources().get(0).get("text"));
        assertEquals("UNVERIFIED", answer.verification().get("status"));
        verify(llm).chatWithSystem(contains("[1] 来源: a.md"), eq("问题"));
    }
    @Test void noContextRefusesWithoutCallingModel() {
        var answer = service("EMPTY", List.of()).ragChat("问题", 5, null);
        assertTrue(answer.reply().contains("无法"));
        assertEquals("EMPTY", answer.retrieval().get("status"));
        verifyNoInteractions(llm, faith);
    }
    @Test void payloadWithoutUsableTextIsNotReferenceContent() {
        Map<String, Object> invalid = new HashMap<>(context(.02));
        invalid.put("text", null);
        var answer = service("OK", List.of(invalid)).ragChat("问题", 5, null);
        assertTrue(answer.sources().isEmpty());
        assertEquals("EMPTY", answer.retrieval().get("status"));
        verifyNoInteractions(llm, faith);
    }
    @Test void lowScoresDoNotFallBackToPureChat() {
        assertTrue(service("OK", List.of(context(.005))).ragChat("问题", 5, null).sources().isEmpty());
        verifyNoInteractions(llm, faith);
    }
    @Test void zeroRerankScoreIsRejectedWithoutCallingModel() {
        Map<String, Object> zero = new HashMap<>(context(.02));
        zero.put("rerank_score", 0.0);
        var answer = service("OK", List.of(zero)).ragChat("无关问题", 5, null);
        assertTrue(answer.reply().contains("无法"));
        assertEquals("EMPTY", answer.retrieval().get("status"));
        assertEquals("UNVERIFIED", answer.verification().get("status"));
        assertTrue(answer.sources().isEmpty());
        verifyNoInteractions(llm, faith);
    }
    @Test void positiveRerankScoreKeepsCandidate() {
        Map<String, Object> relevant = new HashMap<>(context(.02));
        relevant.put("rerank_score", 3.0);
        when(llm.chatWithSystem(anyString(), eq("问题"))).thenReturn("回答");
        when(faith.verify(anyString(), anyString(), anyList())).thenReturn(null);
        var answer = service("OK", List.of(relevant)).ragChat("问题", 5, null);
        assertEquals(1, answer.sources().size());
        assertEquals("回答", answer.reply());
    }
    @Test void outageIsDistinguishedFromNoMatch() {
        var answer = service("UNAVAILABLE", List.of()).ragChat("问题", 5, null);
        assertTrue(answer.reply().contains("不可用"));
    }
    @Test @SuppressWarnings("unchecked") void streamingVerifiesAfterContentAndKeepsSourcesFirst() {
        doAnswer(inv -> { ((Consumer<String>) inv.getArgument(1)).accept("回答"); return null; }).when(llm).chatStream(anyString(), any());
        when(faith.verify(eq("问题"), eq("回答"), anyList())).thenReturn(Map.of("faithfulness", "LOW", "reason", "无依据"));
        List<String> order = new ArrayList<>();
        List<Map<String, Object>> events = new ArrayList<>();
        service("OK", List.of(context(.02))).ragChatStream("问题", 5, null,
                sources -> order.add("sources"), content -> order.add("content"), event -> { order.add(event.keySet().iterator().next()); events.add(event); });
        assertEquals(List.of("sources", "retrieval", "content", "verification"), order);
        assertEquals("LOW", ((Map<?, ?>) events.get(1).get("verification")).get("faithfulness"));
    }
    @Test void streamWithoutContextStillHasExplicitVerificationState() {
        List<Map<String, Object>> events = new ArrayList<>();
        List<String> reply = new ArrayList<>();
        service("EMPTY", List.of()).ragChatStream("问题", 5, null, sources -> {}, reply::add, events::add);
        assertFalse(reply.isEmpty());
        assertEquals("UNVERIFIED", ((Map<?, ?>) events.get(1).get("verification")).get("status"));
        verifyNoInteractions(llm);
    }
    @Test void truncationNeverExceedsBudgetAndDoesNotMutateInput() {
        var context = context(.02);
        assertEquals("参考", IVectorSearchService.truncateContexts(List.of(context), 2).get(0).get("text"));
        assertEquals("参考正文", context.get("text"));
    }
}
