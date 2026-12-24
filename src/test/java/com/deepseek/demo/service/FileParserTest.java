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
import java.nio.file.Files;
import java.nio.file.Path;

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
}
