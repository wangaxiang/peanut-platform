package com.peanut.module.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class KnowledgeTextChunks {
    private static final Pattern HEADING = Pattern.compile("^(?:#{1,6}\\s+|[一二三四五六七八九十]+[、．.]\\s*|[（(][一二三四五六七八九十\\d]+[）)]\\s*|\\d{1,2}[.、]\\s*)(.{1,80})$");
    private static final Pattern NOISE = Pattern.compile("^(?:第\\s*\\d+\\s*页.*|\\d+\\s*/\\s*\\d+|\\d+|目\\s*录)$|[.…·]{3,}\\s*\\d+\\s*$");
    private static final Pattern REFERENCES = Pattern.compile("(?i)^\\s*(?:\\d+[.、]\\s*)?(references|bibliography|参考文献)\\s*[:：]?\\s*$");
    private static final Pattern CITATION_LINE = Pattern.compile("(?i)^\\s*(?:\\[\\d+\\]|\\d+[.)])?\\s*.*(?:\\b(?:19|20)\\d{2}\\b|\\bdoi\\s*:|https?://|^\\[\\d+\\]).*");
    private static final Pattern VARIETY = Pattern.compile("(?:花育|豫花|鲁花|冀花|中花|粤油|苏花|湘花|桂花|远杂|开农|济花)\\s*\\d{1,4}\\s*号?");
    private static final Map<String, List<String>> CATEGORIES = Map.of(
            "栽培技术", List.of("播种", "种植", "整地", "株距", "覆膜", "轮作", "收获", "播期",
                    "sowing", "planting", "tillage", "mulch", "intercropping", "crop rotation", "cultivation", "spacing", "harvesting"),
            "水肥管理", List.of("水肥", "灌溉", "施肥", "墒情", "持水量", "追肥", "滴灌", "钙肥",
                    "irrigation", "fertigation", "fertilizer", "fertilization", "nitrogen", "phosphorus", "potassium", "calcium", "gypsum", "soil moisture"),
            "病虫害防治", List.of("病虫害", "叶斑病", "蛴螬", "药剂", "防治", "农药", "虫害",
                    "disease", "pest", "blight", "leaf spot", "bacterial wilt", "pod rot", "root rot", "aflatoxin", "nematode", "fungicide", "insecticide", "herbicide", "grub", "aphid"),
            "气象防灾", List.of("热害", "积温", "涝灾", "灾害", "预警", "高温", "霜冻",
                    "drought", "waterlogging", "flooding", "heat stress", "cold stress", "chilling", "frost", "salinity"),
            "品种特性", List.of("品种特性", "生育天数", "抗病性", "百果重", "适宜区域", "品种审定",
                    "cultivar", "variety", "varieties", "germplasm", "high-oleic", "oleic acid", "breeding", "genotype"));
    private static final Map<String, List<String>> STAGES = Map.of(
            "苗期", List.of("苗期", "出苗", "seedling", "emergence", "germination"),
            "花针期", List.of("花针期", "下针", "开花", "flowering", "pegging", "anthesis"),
            "结荚期", List.of("结荚期", "结荚", "荚果形成", "podding", "pod formation", "pod development"),
            "饱果期", List.of("饱果期", "鼓粒", "充实期", "pod filling", "seed filling"),
            "收获期", List.of("收获期", "成熟期", "采收", "harvest", "maturity", "storage", "drying"));
    private static final int SIZE = 500;
    private static final int OVERLAP = 100;

    record Tags(String category, String variety, String growthStage) {}
    record Block(String section, String body) {}
    record Parsed(String title, int count, List<Block> samples, Tags tags) {}

    private final ObjectMapper json;
    private final BufferedWriter spool;
    private final StringBuilder text = new StringBuilder();
    private final List<Block> samples = new ArrayList<>();
    private final Map<String, Integer> categories = new LinkedHashMap<>();
    private final Map<String, Integer> stages = new LinkedHashMap<>();
    private final Map<String, Integer> varieties = new LinkedHashMap<>();
    private String section = "正文";
    private int count;
    private boolean newText;

    private KnowledgeTextChunks(ObjectMapper json, BufferedWriter spool) {
        this.json = json;
        this.spool = spool;
    }

    static Parsed parse(Path path, Path chunks, String filename, String explicitTitle, Tags defaults, ObjectMapper json) throws IOException {
        try (var input = Files.newBufferedReader(path); var spool = Files.newBufferedWriter(chunks)) {
            var processor = new KnowledgeTextChunks(json, spool);
            var initial = new ArrayDeque<String>();
            for (int i = 0; i < 12; i++) {
                String line = input.readLine();
                if (line == null) break;
                initial.add(line);
            }
            String title = explicitTitle.isBlank() ? extractTitle(initial, filename) : explicitTitle.strip();
            processor.consume(input, initial, title);
            if (processor.count == 0) throw new IllegalArgumentException("资料没有可导入的正文");
            return new Parsed(title, processor.count, List.copyOf(processor.samples),
                    new Tags(defaults.category().isBlank() ? winner(processor.categories) : defaults.category(),
                            defaults.variety().isBlank() ? winner(processor.varieties) : defaults.variety(),
                            defaults.growthStage().isBlank() ? winner(processor.stages) : defaults.growthStage()));
        }
    }

    private static String extractTitle(Iterable<String> initial, String filename) {
        for (String line : initial) {
            String clean = line.strip().replaceFirst("^#{1,6}\\s+", "");
            if (clean.length() >= 4 && clean.length() <= 100 && clean.matches(".*\\p{L}.*") &&
                    !clean.matches("(?i)^(?:资料编号|来源|正文|版本|作者|摘要|关键词|状态|目录|abstract|references)(?:[:：\\s].*|$)") &&
                    !clean.matches(".*[。！？；;]$") && !NOISE.matcher(clean).find()) return clean;
        }
        return filename.substring(0, Math.min(filename.length(), 200));
    }

    private void consume(BufferedReader reader, ArrayDeque<String> pending, String title) throws IOException {
        for (String line; (line = next(reader, pending)) != null;) {
            line = line.strip();
            if (line.isBlank() || NOISE.matcher(line).find()) continue;
            if (REFERENCES.matcher(line).matches()) {
                var following = new ArrayDeque<String>();
                int relevant = 0;
                int bibliography = 0;
                while (relevant < 8) {
                    String value = next(reader, pending);
                    if (value == null) break;
                    following.add(value);
                    if (value.isBlank()) continue;
                    relevant++;
                    if (!value.matches(".*\\p{IsHan}.*") && CITATION_LINE.matcher(value).matches()) bibliography++;
                }
                if (relevant > 0 && bibliography * 4 >= relevant * 3) break;
                while (!following.isEmpty()) pending.addFirst(following.removeLast());
            }
            var heading = HEADING.matcher(line);
            if (heading.matches()) {
                flush();
                section = heading.group(1).strip();
                score(section);
                if (section.equals(title)) append(section);
            } else {
                score(line);
                append(line);
            }
        }
        flush();
    }

    private static String next(BufferedReader input, ArrayDeque<String> pending) throws IOException {
        return pending.isEmpty() ? input.readLine() : pending.removeFirst();
    }

    private void append(String line) throws IOException {
        if (!text.isEmpty()) text.append('\n');
        text.append(line);
        newText = true;
        while (text.length() > SIZE + 20) {
            int end = SIZE;
            for (int i = SIZE - 1; i >= SIZE - 70; i--) {
                if ("\n。！？；".indexOf(text.charAt(i)) >= 0) {
                    end = i + 1;
                    break;
                }
            }
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            write(text.substring(0, end));
            int offset = end - OVERLAP;
            if (Character.isLowSurrogate(text.charAt(offset))) offset--;
            text.delete(0, offset);
        }
    }

    private void flush() throws IOException {
        if (newText) write(text.toString());
        text.setLength(0);
        newText = false;
    }

    private void write(String body) throws IOException {
        if (body.isBlank()) return;
        var block = new Block(section, body.strip());
        spool.write(json.writeValueAsString(block));
        spool.newLine();
        if (samples.size() < 3) samples.add(block);
        count++;
    }

    private void score(String line) {
        String lowered = line.toLowerCase(Locale.ROOT);
        CATEGORIES.forEach((tag, words) -> addScore(categories, tag, words, lowered));
        STAGES.forEach((tag, words) -> addScore(stages, tag, words, lowered));
        var matcher = VARIETY.matcher(line);
        while (matcher.find()) varieties.merge(matcher.group().replaceAll("\\s+", ""), 1, Integer::sum);
    }

    private static void addScore(Map<String, Integer> scores, String tag, List<String> words, String line) {
        int score = (int) words.stream().filter(line::contains).count();
        if (score > 0) scores.merge(tag, score, Integer::sum);
    }

    private static String winner(Map<String, Integer> scores) {
        return scores.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).map(Map.Entry::getKey).findFirst().orElse("");
    }
}
