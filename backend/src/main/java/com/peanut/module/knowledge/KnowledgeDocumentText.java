package com.peanut.module.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVFormat;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.rtf.RTFEditorKit;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class KnowledgeDocumentText {
    private KnowledgeDocumentText() {}

    static boolean render(Path source, String format, Writer out, ObjectMapper json) throws IOException {
        switch (format) {
            case "txt", "md", "manual" -> {
                try (var reader = decoded(source)) {
                    reader.transferTo(out);
                }
            }
            case "docx" -> {
                try (var input = Files.newInputStream(source); var doc = new XWPFDocument(input)) {
                    for (var element : doc.getBodyElements()) {
                        switch (element) {
                            case org.apache.poi.xwpf.usermodel.XWPFParagraph paragraph -> {
                                String heading = paragraph.getStyle();
                                line(out, heading != null && heading.toLowerCase(Locale.ROOT).startsWith("heading")
                                        ? "# " + paragraph.getText() : paragraph.getText());
                            }
                            case org.apache.poi.xwpf.usermodel.XWPFTable table -> {
                                for (var row : table.getRows()) {
                                    line(out, String.join("；", row.getTableCells().stream().map(cell -> cell.getText()).toList()));
                                }
                            }
                            default -> { }
                        }
                    }
                }
            }
            case "doc" -> {
                try (var input = Files.newInputStream(source); var doc = new HWPFDocument(input);
                     var extractor = new WordExtractor(doc)) {
                    for (String part : extractor.getParagraphText()) line(out, part);
                }
            }
            case "rtf" -> {
                try (var input = Files.newInputStream(source)) {
                    var doc = new DefaultStyledDocument();
                    new RTFEditorKit().read(input, doc, 0);
                    out.write(doc.getText(0, doc.getLength()));
                } catch (BadLocationException invalid) {
                    throw new IOException("无法提取 RTF 正文", invalid);
                }
            }
            case "xlsx", "xls" -> spreadsheet(source, out);
            case "csv" -> {
                try (var reader = decoded(source); var table = CSVFormat.DEFAULT.builder()
                        .setHeader().setSkipHeaderRecord(true).build().parse(reader)) {
                    List<String> headers = table.getHeaderNames();
                    for (var row : table) line(out, labelled(headers, row.toList()));
                }
            }
            case "json", "jsonl" -> {
                try (var reader = decoded(source); var parser = json.createParser(reader)) {
                    while (parser.nextToken() != null) {
                        if (parser.currentToken().isStructEnd() || parser.currentToken() ==
                                com.fasterxml.jackson.core.JsonToken.START_ARRAY) continue;
                        JsonNode value = json.readTree(parser);
                        line(out, semantic(value));
                    }
                }
            }
            case "pptx" -> {
                try (var input = Files.newInputStream(source); var show = new XMLSlideShow(input)) {
                    int index = 0;
                    for (var slide : show.getSlides()) {
                        String title = slide.getTitle();
                        line(out, "# " + (title == null || title.isBlank() ? "第 " + (index + 1) + " 张幻灯片" : title));
                        for (var shape : slide.getShapes()) {
                            if (shape instanceof XSLFTextShape text) {
                                String content = text.getText();
                                if (content != null && !content.equals(title)) line(out, content);
                            }
                        }
                        if (slide.getNotes() != null) {
                            for (var shape : slide.getNotes().getShapes()) {
                                if (shape instanceof XSLFTextShape text &&
                                        text.getPlaceholder() == org.apache.poi.sl.usermodel.Placeholder.BODY) {
                                    String content = text.getText();
                                    if (content != null) line(out, content);
                                }
                            }
                        }
                        index++;
                    }
                }
            }
            case "html", "htm", "url" -> html(source, out);
            default -> { return false; }
        }
        return true;
    }

    private static void spreadsheet(Path source, Writer out) throws IOException {
        try (var book = WorkbookFactory.create(source.toFile(), null, true)) {
            var display = new DataFormatter(Locale.CHINA);
            display.setUseCachedValuesForFormulaCells(true);
            for (var sheet : book) {
                line(out, "# " + sheet.getSheetName());
                List<String> headers = List.of();
                for (var row : sheet) {
                    if (headers.isEmpty()) {
                        var values = new ArrayList<String>();
                        for (int column = 0; column < row.getLastCellNum(); column++) {
                            values.add(display.formatCellValue(row.getCell(column)));
                        }
                        if (values.stream().anyMatch(value -> !value.isBlank())) headers = values;
                    } else {
                        var values = new ArrayList<String>();
                        for (int column = 0; column < Math.max(headers.size(), row.getLastCellNum()); column++) {
                            values.add(display.formatCellValue(row.getCell(column)));
                        }
                        line(out, labelled(headers, values));
                    }
                }
            }
        }
    }

    private static String labelled(List<String> headers, List<String> values) {
        var line = new ArrayList<String>();
        for (int index = 0; index < values.size(); index++) {
            if (values.get(index).isBlank()) continue;
            String header = index < headers.size() && !headers.get(index).isBlank() ? headers.get(index) : "第 " + (index + 1) + " 列";
            line.add(header + "：" + values.get(index).strip());
        }
        return String.join("；", line);
    }

    private static String semantic(JsonNode node) {
        if (node.isObject()) {
            var parts = new ArrayList<String>();
            node.fields().forEachRemaining(entry -> parts.add(entry.getKey() + "：" + semantic(entry.getValue())));
            return String.join("；", parts);
        }
        if (node.isArray()) {
            var parts = new ArrayList<String>();
            node.forEach(item -> parts.add(semantic(item)));
            return String.join("，", parts);
        }
        return node.asText();
    }

    private static void html(Path source, Writer out) throws IOException {
        var doc = Jsoup.parse(source.toFile(), null);
        doc.select("script,style,noscript,nav,header,footer,aside,form").remove();
        Element main = doc.selectFirst("article,main,[role=main]");
        if (main == null) main = doc.body();
        if (!doc.title().isBlank()) line(out, "# " + doc.title());
        var text = new StringBuilder();
        NodeTraversor.traverse(new NodeVisitor() {
            @Override public void head(org.jsoup.nodes.Node node, int depth) {
                if (node instanceof org.jsoup.nodes.TextNode body) text.append(body.text());
                if (node.normalName().matches("h[1-6]")) text.append("\n# ");
                if (node.normalName().equals("br")) text.append('\n');
            }
            @Override public void tail(org.jsoup.nodes.Node node, int depth) {
                if (node instanceof Element element && element.isBlock()) text.append('\n');
                if (node.normalName().matches("td|th")) text.append(' ');
            }
        }, main);
        out.write(text.toString());
    }

    private static BufferedReader decoded(Path path) throws IOException {
        Charset charset = StandardCharsets.UTF_8;
        try (var reader = Files.newBufferedReader(path, charset)) {
            char[] buffer = new char[8192];
            while (reader.read(buffer) != -1) { }
        } catch (CharacterCodingException malformed) {
            charset = Charset.forName("GB18030");
        }
        var reader = Files.newBufferedReader(path, charset);
        reader.mark(1);
        if (reader.read() != '\ufeff') reader.reset();
        return reader;
    }

    private static void line(Writer writer, String value) throws IOException {
        if (!value.isBlank()) {
            writer.write(value.strip());
            writer.write('\n');
        }
    }
}
