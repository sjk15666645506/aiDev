package com.deepseek.demo.service;

import java.util.*;

public interface IVectorSearchService {
    int MAX_CONTEXT_CHARS = 12000;

    record SearchResultDTO(List<Map<String, Object>> results, String status, List<String> warnings) {}

    SearchResultDTO searchHybrid(String question, int limit, String collection, String vectorName);
    SearchResultDTO searchDocsWithFullContent(String question, int limit);

    static List<Map<String, Object>> truncateContexts(List<Map<String, Object>> contexts, int maxChars) {
        if (contexts == null || contexts.isEmpty()) return List.of();
        int remaining = maxChars > 0 ? maxChars : MAX_CONTEXT_CHARS;
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> ctx : contexts) {
            if (remaining == 0) break;
            String text = (String) ctx.getOrDefault("text", "");
            Map<String, Object> copy = new HashMap<>(ctx);
            int take = Math.min(text.length(), remaining);
            copy.put("text", text.substring(0, take));
            result.add(copy);
            remaining -= take;
        }
        return result;
    }
}
