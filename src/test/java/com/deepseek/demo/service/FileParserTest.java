package com.deepseek.demo.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xslf.usermodel.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class FileParserTest {

    private final FileParser parser = new FileParser();

    @TempDir
    Path tempDir;

    @Test
    void shouldExtractTextFromPdf() throws IOException {
        Path pdf = tempDir.resolve("sample.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("Hello PDF");
                cs.endText();
            }
            doc.save(pdf.toFile());
        }

        String text = parser.extractText(pdf);

        assertTrue(text.contains("Hello PDF"));
    }

    @Test
    void shouldExtractTextFromPptx() throws IOException {
        Path pptx = tempDir.resolve("slides.pptx");
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.setText("标题内容");
            XSLFTable table = slide.createTable();
            XSLFTableRow row = table.addRow();
            row.addCell().setText("表格单元格");
            try (OutputStream out = Files.newOutputStream(pptx)) {
                ppt.write(out);
            }
        }

        String text = parser.extractText(pptx);

        assertTrue(text.contains("标题内容"));
        assertTrue(text.contains("表格单元格"));
    }

    @Test
    void shouldThrowWhenPdfCorrupted() throws IOException {
        Path pdf = tempDir.resolve("broken.pdf");
        Files.writeString(pdf, "not a pdf");

        assertThrows(IOException.class, () -> parser.extractText(pdf));
    }

    @Test
    void shouldThrowWhenFormatUnsupported() throws IOException {
        Path file = tempDir.resolve("data.bin");
        Files.writeString(file, "abc");

        assertThrows(IOException.class, () -> parser.extractText(file));
    }

    @Test
    void shouldExtractSpineOrderedTextFromEpubWithoutScriptAndStyle() throws IOException {
        Path epub = tempDir.resolve("book.epub");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(epub))) {
            putZipEntry(zip, "mimetype", "application/epub+zip");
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
                      <spine>
                        <itemref idref="c1"/>
                        <itemref idref="c2"/>
                      </spine>
                    </package>
                    """);
            putZipEntry(zip, "OEBPS/chapter1.xhtml", """
                    <html><head><title>t</title><style>p{color:red}</style></head>
                    <body><h1>第一章 标题</h1><p>第一段<strong>内容</strong>。</p><script>alert(1)</script></body></html>
                    """);
            putZipEntry(zip, "OEBPS/chapter2.xhtml", """
                    <html><body><h1>第二章 标题</h1><p>第二段内容</p></body></html>
                    """);
        }

        String text = parser.extractText(epub);

        assertTrue(text.contains("第一章 标题\n\n第一段内容。"));
        assertTrue(text.contains("第二段内容"));
        assertTrue(text.indexOf("第一章") < text.indexOf("第二章"));
        assertFalse(text.contains("alert"));
        assertFalse(text.contains("color:red"));

        List<FileParser.TextSection> sections = parser.extractSections(epub);
        assertEquals(2, sections.size());
        assertEquals("第 1 章", sections.get(0).location());
        assertEquals("第 2 章", sections.get(1).location());
        assertTrue(sections.get(0).text().contains("第一段内容。"));
    }

    @Test
    void shouldReturnPageLocationsFromPdfSections() throws IOException {
        Path pdf = tempDir.resolve("two-pages.pdf");
        try (PDDocument doc = new PDDocument()) {
            for (String content : List.of("Page One", "Page Two")) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(PDType1Font.HELVETICA, 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(content);
                    cs.endText();
                }
            }
            doc.save(pdf.toFile());
        }

        List<FileParser.TextSection> sections = parser.extractSections(pdf);

        assertEquals(2, sections.size());
        assertEquals("第 1 页", sections.get(0).location());
        assertTrue(sections.get(0).text().contains("Page One"));
        assertEquals("第 2 页", sections.get(1).location());
        assertTrue(sections.get(1).text().contains("Page Two"));
    }

    @Test
    void shouldExtractTextFromLegacyAndModernExcel() throws IOException {
        Path xls = tempDir.resolve("legacy.xls");
        try (var wb = new org.apache.poi.hssf.usermodel.HSSFWorkbook();
             OutputStream out = Files.newOutputStream(xls)) {
            var row = wb.createSheet("旧表").createRow(0);
            row.createCell(0).setCellValue("旧版文本");
            row.createCell(1).setCellValue(42);
            wb.write(out);
        }
        Path xlsx = tempDir.resolve("modern.xlsx");
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             OutputStream out = Files.newOutputStream(xlsx)) {
            var row = wb.createSheet("新表").createRow(0);
            row.createCell(0).setCellValue("新版文本");
            wb.write(out);
        }

        String legacyText = parser.extractText(xls);
        String modernText = parser.extractText(xlsx);
        assertTrue(legacyText.contains("旧版文本"));
        assertTrue(legacyText.contains("42"));
        assertTrue(modernText.contains("新版文本"));
    }

    private void putZipEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
