package com.deepseek.demo.controller;

import com.deepseek.demo.service.FileParser;
import com.deepseek.demo.service.IVectorSearchService;
import com.deepseek.demo.service.MeiliSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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

    @Test
    void shouldSplitLongParagraphAndDeleteOldChunksBeforeUpsert() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "long.md", "text/markdown",
                "字".repeat(4000).getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/knowledge/ingest/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(4))
                .andExpect(jsonPath("$.file").value("long.md"));

        InOrder order = inOrder(vectorService);
        order.verify(vectorService).deleteDoc("long.md");

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> indexCaptor = ArgumentCaptor.forClass(Integer.class);
        order.verify(vectorService, times(4))
                .upsertDoc(anyString(), textCaptor.capture(), eq("long.md"),
                        indexCaptor.capture(), eq(4), isNull());

        List<String> texts = textCaptor.getAllValues();
        assertEquals(List.of(1500, 1500, 1500, 400), texts.stream().map(String::length).toList());
        assertEquals(List.of(0, 1, 2, 3), indexCaptor.getAllValues());
    }

    @Test
    void shouldKeepNormalParagraphsInSingleChunk() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "upload-short.md", "text/markdown",
                "段落一\n\n段落二".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/knowledge/ingest/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(1))
                .andExpect(jsonPath("$.file").value("upload-short.md"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(vectorService).deleteDoc("upload-short.md");
        verify(vectorService).upsertDoc(anyString(), textCaptor.capture(),
                eq("upload-short.md"), eq(0), eq(1), isNull());
        assertTrue(textCaptor.getValue().contains("段落一"));
        assertTrue(textCaptor.getValue().contains("段落二"));
    }

    @Test
    void shouldListIndexedDocuments() throws Exception {
        when(vectorService.listDocuments()).thenReturn(List.of(
                Map.of("filePath", "a.md", "fileName", "a.md", "chunks", 3)));

        mockMvc.perform(get("/api/knowledge/docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].filePath").value("a.md"))
                .andExpect(jsonPath("$.documents[0].fileName").value("a.md"))
                .andExpect(jsonPath("$.documents[0].chunks").value(3));
    }

    @Test
    void shouldDeleteDocumentChunksByFilePath() throws Exception {
        when(vectorService.listDocChunkIds("a.md")).thenReturn(List.of("id-1", "id-2"));

        mockMvc.perform(post("/api/knowledge/docs/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("filePath", "a.md"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value("a.md"));

        verify(vectorService).deleteDoc("a.md");
        verify(meiliSearchService).deleteDocuments("aiknowledge-doc", List.of("id-1", "id-2"));
    }

    @Test
    void shouldAttachChapterLocationWhenUploadingEpub() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            putZipEntry(zip, "META-INF/container.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                    """);
            putZipEntry(zip, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <manifest>
                        <item id="c1" href="chapter1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="chapter2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
                    </package>
                    """);
            putZipEntry(zip, "OEBPS/chapter1.xhtml", "<html><body><p>第一章内容</p></body></html>");
            putZipEntry(zip, "OEBPS/chapter2.xhtml", "<html><body><p>第二章内容</p></body></html>");
        }
        MockMultipartFile file = new MockMultipartFile(
                "file", "book.epub", "application/epub+zip", out.toByteArray());
        when(vectorService.listDocChunkIds("book.epub")).thenReturn(List.of("old-1"));

        mockMvc.perform(multipart("/api/knowledge/ingest/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(1))
                .andExpect(jsonPath("$.file").value("book.epub"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> locationCaptor = ArgumentCaptor.forClass(String.class);
        verify(vectorService).deleteDoc("book.epub");
        verify(vectorService).upsertDoc(anyString(), textCaptor.capture(),
                eq("book.epub"), eq(0), eq(1), locationCaptor.capture());

        // 两章都短于分片上限，合并为一个分片，位置记录为跨章范围
        assertEquals("第 1–2 章", locationCaptor.getValue());
        String text = textCaptor.getValue();
        assertTrue(text.contains("第一章内容"));
        assertTrue(text.contains("第二章内容"));
        assertFalse(text.contains("LOC:"));

        // Meilisearch 增量同步：删旧分片文档、写入新分片文档（含 location 与文件名）
        verify(meiliSearchService).deleteDocuments("aiknowledge-doc", List.of("old-1"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> meiliDocsCaptor = ArgumentCaptor.forClass(List.class);
        verify(meiliSearchService).addDocuments(eq("aiknowledge-doc"), meiliDocsCaptor.capture());
        List<Map<String, Object>> meiliDocs = meiliDocsCaptor.getValue();
        assertEquals(1, meiliDocs.size());
        Map<String, Object> meiliDoc = meiliDocs.get(0);
        assertNotNull(meiliDoc.get("id"));
        assertEquals("book.epub", meiliDoc.get("file_path"));
        assertEquals("book.epub", meiliDoc.get("file_name"));
        assertEquals(0, meiliDoc.get("chunk_index"));
        assertEquals("第 1–2 章", meiliDoc.get("location"));
        assertTrue(String.valueOf(meiliDoc.get("text")).contains("第一章内容"));
    }

    private void putZipEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
