package com.deepseek.demo.service;

import java.util.*;

public interface IVectorSearchService {
    int MAX_CONTEXT_CHARS = 12000;

    List<Map<String, Object>> searchHybrid(String question, int limit, String collection, String vectorName);
    List<Map<String, Object>> searchDocs(String question, int limit);
    List<Map<String, Object>> searchDocsWithFullContent(String question, int limit);
    void upsertDoc(String id, String text, String fileId, int chunkIndex, int totalChunks, String location);
    void deleteDoc(String fileId);
    /** 获取某文档当前全部分片 id */
    List<String> listDocChunkIds(String fileId);
    /** 已入库文档列表：按 file_path 聚合，返回 filePath/fileName/chunks */
    List<Map<String, Object>> listDocuments();
    String fetchCompleteDocContent(String fileId);
    int getQdrantPort();

    static List<Map<String, Object>> truncateContexts(List<Map<String, Object>> contexts, int maxChars) {
        if (contexts == null || contexts.isEmpty()) return contexts;
        if (maxChars <= 0) maxChars = MAX_CONTEXT_CHARS;

        // 保持传入顺序（RRF 序或精排序），按字符预算截断，不再按 score 重排
        List<Map<String, Object>> result = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> ctx : contexts) {
            String text = (String) ctx.get("text");
            int len = text != null ? text.length() : 0;
            if (result.isEmpty() || total + len <= maxChars) {
                result.add(ctx);
                total += len;
            } else {
                break;
            }
        }
        return result;
    }
}
