package com.deepseek.demo.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@Component
public class FileParser {

    private static final Logger log = LoggerFactory.getLogger(FileParser.class);

    /** 解析结果分段：location 为可展示的位置（如「第 3 页」「第 2 章」），无页/章概念的格式为 null */
    public record TextSection(String location, String text) {}

    /** 根据文件扩展名选择解析方式，返回带位置信息的分段列表
     * @param path 文件绝对路径
     * @return 分段列表
     * @throws IOException 文件读取失败或格式不支持 */
    public List<TextSection> extractSections(Path path) throws IOException {
        String name = path.toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot > -1 ? name.substring(dot) : "";
        return switch (ext) {
            case ".docx" -> List.of(new TextSection(null, extractDocx(path)));
            case ".pdf" -> extractPdfSections(path);
            case ".pptx" -> extractPptxSections(path);
            case ".xlsx", ".xls" -> List.of(new TextSection(null, extractExcel(path)));
            case ".epub" -> extractEpubSections(path);
            case ".txt", ".md", ".csv", ".json", ".xml", ".yml", ".yaml",
                    ".properties", ".html", ".css" -> List.of(new TextSection(null, Files.readString(path)));
            default -> throw new IOException("不支持的文件格式: " + path);
        };
    }

    /** 提取纯文本（各分段按空行拼接），供不关心位置的调用方使用 */
    public String extractText(Path path) throws IOException {
        return extractSections(path).stream()
                .map(TextSection::text)
                .filter(text -> text != null && !text.isBlank())
                .collect(Collectors.joining("\n\n"));
    }

    /** 解析 .docx 文件为纯文本（使用 Apache POI）
     * @param path Word 文件路径
     * @return 段落文本 */
    private String extractDocx(Path path) throws IOException {
        log.debug("解析Word: {}", path);
        try (XWPFDocument doc = new XWPFDocument(Files.newInputStream(path));
             XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
            return extractor.getText();
        }
    }

    /** 解析 .pdf 文件为按页分段文本（使用 PDFBox，仅提取文字层，扫描件无文字层会返回空）
     * @param path PDF 文件路径
     * @return 非空页的分段列表，location 为「第 N 页」 */
    private List<TextSection> extractPdfSections(Path path) throws IOException {
        log.debug("解析PDF: {}", path);
        try (PDDocument doc = PDDocument.load(Files.newInputStream(path))) {
            List<TextSection> sections = new ArrayList<>();
            int pages = doc.getNumberOfPages();
            for (int p = 1; p <= pages; p++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(doc);
                if (text != null && !text.isBlank()) {
                    sections.add(new TextSection("第 " + p + " 页", text.strip()));
                }
            }
            return sections;
        } catch (IOException e) {
            throw new IOException("PDF 解析失败（文件损坏或已加密）: " + path, e);
        }
    }

    /** 解析 .pptx 文件为按页分段文本（使用 Apache POI），逐页提取文本框与表格内容
     * @param path PPTX 文件路径
     * @return 非空幻灯片的分段列表，location 为「第 N 页」 */
    private List<TextSection> extractPptxSections(Path path) throws IOException {
        log.debug("解析PPTX: {}", path);
        try (InputStream is = Files.newInputStream(path);
             XMLSlideShow ppt = new XMLSlideShow(is)) {
            List<TextSection> sections = new ArrayList<>();
            int page = 0;
            for (XSLFSlide slide : ppt.getSlides()) {
                page++;
                StringBuilder sb = new StringBuilder();
                for (XSLFShape shape : slide.getShapes()) {
                    appendShapeText(shape, sb);
                }
                String text = sb.toString().strip();
                if (!text.isEmpty()) {
                    sections.add(new TextSection("第 " + page + " 页", text));
                }
            }
            return sections;
        }
    }

    /** 追加单个 PPT 形状中的文本，文本框直接提取，表格按行以制表符拼接
     * @param shape PPT 形状
     * @param sb 输出缓冲 */
    private void appendShapeText(XSLFShape shape, StringBuilder sb) {
        if (shape instanceof XSLFTextShape textShape) {
            String text = textShape.getText();
            if (text != null && !text.isBlank()) {
                sb.append(text).append('\n');
            }
        } else if (shape instanceof XSLFTable table) {
            for (XSLFTableRow row : table.getRows()) {
                for (XSLFTableCell cell : row.getCells()) {
                    String text = cell.getText();
                    if (text != null && !text.isBlank()) {
                        sb.append(text).append('\t');
                    }
                }
                sb.append('\n');
            }
        }
    }

    /** 解析 .xlsx/.xls 文件为制表符分隔文本（使用 Apache POI）
     * 逐 sheet 逐行逐列读取，多 sheet 间用分隔线标记
     * @param path Excel 文件路径
     * @return 所有 sheet 的表格文本 */
    private String extractExcel(Path path) throws IOException {
        log.debug("解析Excel: {}", path);
        try (InputStream is = Files.newInputStream(path);
             Workbook wb = new XSSFWorkbook(is)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < wb.getNumberOfSheets(); i++) {
                Sheet sheet = wb.getSheetAt(i);
                String sheetName = sheet.getSheetName();
                if (wb.getNumberOfSheets() > 1) {
                    sb.append("===== Sheet: ").append(sheetName).append(" =====\n\n");
                }
                for (Row row : sheet) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        Cell cell = row.getCell(c);
                        if (cell != null) {
                            String val = getCellValue(cell);
                            if (!val.isEmpty()) {
                                sb.append(val).append("\t");
                            }
                        }
                    }
                    sb.append('\n');
                }
                sb.append('\n');
            }
            return sb.toString().strip();
        }
    }

    /** 读取 Excel 单元格中的文本值，自动处理 STRING/NUMERIC/BOOLEAN/FORMULA 类型
     * @param cell POI Cell 对象
     * @return 单元格文本 */
    private String getCellValue(Cell cell) {
        switch (cell.getCellType()) {
            case STRING:
                return cell.getStringCellValue().strip();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toString();
                }
                double val = cell.getNumericCellValue();
                if (val == Math.floor(val) && !Double.isInfinite(val)) {
                    return String.valueOf((long) val);
                }
                return String.valueOf(val);
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            case FORMULA:
                try {
                    return String.valueOf(cell.getNumericCellValue());
                } catch (Exception e) {
                    return cell.getStringCellValue();
                }
            default:
                return "";
        }
    }

    /** EPUB 解析时作为段落分隔的块级标签 */
    private static final Set<String> EPUB_BLOCK_TAGS = Set.of(
            "p", "div", "section", "article", "h1", "h2", "h3", "h4", "h5", "h6",
            "li", "blockquote", "pre", "tr", "td", "th");

    /** 解析 .epub 电子书为按章分段文本：按 OPF spine 顺序读取各 XHTML 章节并提取正文
     * @param path epub 文件路径
     * @return 非空章节的分段列表，location 为「第 N 章」 */
    private List<TextSection> extractEpubSections(Path path) throws IOException {
        log.debug("解析EPUB: {}", path);
        try (ZipFile zip = new ZipFile(path.toFile())) {
            List<String> chapterHrefs = resolveSpineHrefs(zip, path);
            List<TextSection> sections = new ArrayList<>();
            int chapterNo = 0;
            for (String href : chapterHrefs) {
                ZipEntry entry = zip.getEntry(href);
                if (entry == null) continue;
                String html;
                try (InputStream is = zip.getInputStream(entry)) {
                    html = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                }
                Document doc = Jsoup.parse(html);
                doc.select("script, style, head").remove();
                if (doc.body() == null) continue;
                StringBuilder chapter = new StringBuilder();
                appendEpubText(doc.body(), chapter);
                String text = chapter.toString().replace('\r', '\n')
                        .replaceAll("[ \\t\\f\\x0B]+", " ")
                        .replaceAll(" *\\n *", "\n")
                        .replaceAll("\\n{3,}", "\n\n")
                        .strip();
                if (!text.isEmpty()) {
                    chapterNo++;
                    sections.add(new TextSection("第 " + chapterNo + " 章", text));
                }
            }
            return sections;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("EPUB 解析失败（文件损坏或格式异常）: " + path, e);
        }
    }

    /** 解析 OPF 清单并按 spine 顺序产出章节 XHTML 的 zip 内路径 */
    private List<String> resolveSpineHrefs(ZipFile zip, Path path) throws IOException {
        try {
            String opfPath = findOpfPath(zip, path);
            org.w3c.dom.Document opf = parseXml(readZipEntry(zip, opfPath));
            String opfDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";

            Map<String, String> manifest = new HashMap<>();
            org.w3c.dom.NodeList items = opf.getElementsByTagNameNS("*", "item");
            for (int i = 0; i < items.getLength(); i++) {
                org.w3c.dom.Element item = (org.w3c.dom.Element) items.item(i);
                String href = item.getAttribute("href");
                if (!href.isBlank()) {
                    manifest.put(item.getAttribute("id"), opfDir + href);
                }
            }

            List<String> hrefs = new ArrayList<>();
            org.w3c.dom.NodeList itemrefs = opf.getElementsByTagNameNS("*", "itemref");
            for (int i = 0; i < itemrefs.getLength(); i++) {
                org.w3c.dom.Element ref = (org.w3c.dom.Element) itemrefs.item(i);
                String href = manifest.get(ref.getAttribute("idref"));
                if (href != null) {
                    hrefs.add(href);
                }
            }
            return hrefs;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("EPUB 解析失败（文件损坏或格式异常）: " + path, e);
        }
    }

    /** 从 META-INF/container.xml 解析 OPF 清单路径 */
    private String findOpfPath(ZipFile zip, Path path) throws Exception {
        ZipEntry container = zip.getEntry("META-INF/container.xml");
        if (container == null) {
            throw new IOException("EPUB 缺少 META-INF/container.xml: " + path);
        }
        byte[] bytes;
        try (InputStream is = zip.getInputStream(container)) {
            bytes = is.readAllBytes();
        }
        org.w3c.dom.Document doc = parseXml(bytes);
        org.w3c.dom.NodeList rootfiles = doc.getElementsByTagNameNS("*", "rootfile");
        if (rootfiles.getLength() == 0) {
            throw new IOException("EPUB 缺少 rootfile 定义: " + path);
        }
        return ((org.w3c.dom.Element) rootfiles.item(0)).getAttribute("full-path");
    }

    /** 解析 XML，禁用 DOCTYPE 防止 XXE */
    private org.w3c.dom.Document parseXml(byte[] bytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    /** 读取 epub zip 内指定条目的字节 */
    private byte[] readZipEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("EPUB 缺少条目: " + name);
        }
        try (InputStream is = zip.getInputStream(entry)) {
            return is.readAllBytes();
        }
    }

    /** 递归遍历章节节点收集正文，块级元素前后插入换行以保留段落 */
    private void appendEpubText(Node node, StringBuilder sb) {
        if (node instanceof TextNode textNode) {
            sb.append(textNode.getWholeText());
        } else if (node instanceof Element element) {
            boolean block = EPUB_BLOCK_TAGS.contains(element.tagName());
            if (block) sb.append('\n');
            for (Node child : element.childNodes()) {
                appendEpubText(child, sb);
            }
            if (block) sb.append('\n');
        }
    }
}
