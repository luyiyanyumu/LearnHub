package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelRouting;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** Bounded client for the assigned PP-StructureV3 service profile. */
@Service
public class DocumentStructureClient {
    private static final String ENGINE = "pp-structurev3";
    static final String PROFILE = "high-quality-v2";
    private static final String MISSING = "请在「设置 → 模型 → OCR 模型」为高精度版面 OCR 选择已保存的档案";
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_BLOCKS = 5000;
    private static final Duration PAGE_TIMEOUT = Duration.ofSeconds(250);
    private final OcrModelRouting routing;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();
    private final ModelUsageService usage;

    public DocumentStructureClient(OcrModelRouting routing) {
        this(routing, null);
    }

    @Autowired
    public DocumentStructureClient(OcrModelRouting routing, ModelUsageService usage) {
        this.routing = routing;
        this.usage = usage;
    }

    private OcrModelRouting.Endpoint target() {
        return routing.resolve(ModelRouting.TASK_OCR_STRUCTURE);
    }

    public record TableMerge(int row, int col, int rowspan, int colspan) { }

    public record Block(String type, String text, double[] rect, Double confidence, int level,
                        List<List<String>> rows, String latex, String language, String questionText,
                        int headerRows, List<TableMerge> merges, String caption) {
        public Block {
            if ("formula".equals(type)) {
                var snippet = DocumentCodeFromFormula.detect(text, latex);
                if (snippet != null) {
                    type = "code";
                    text = snippet.code();
                    language = snippet.language();
                    latex = "";
                }
            }
        }

        public Block(String type, String text, double[] rect, Double confidence, int level,
                     List<List<String>> rows, String latex) {
            this(type, text, rect, confidence, level, rows, latex, "");
        }
        public Block(String type, String text, double[] rect, Double confidence, int level,
                     List<List<String>> rows, String latex, String language) {
            this(type, text, rect, confidence, level, rows, latex, language, null);
        }
        public Block(String type, String text, double[] rect, Double confidence, int level,
                     List<List<String>> rows, String latex, String language, String questionText) {
            this(type, text, rect, confidence, level, rows, latex, language, questionText, 0, List.of());
        }
        public Block(String type, String text, double[] rect, Double confidence, int level,
                     List<List<String>> rows, String latex, String language, String questionText,
                     int headerRows, List<TableMerge> merges) {
            this(type, text, rect, confidence, level, rows, latex, language, questionText, headerRows, merges, null);
        }
    }
    public record Result(int width, int height, List<Block> blocks, List<String> warnings) { }

    public boolean configured() {
        try { return target() != null; }
        catch (IllegalStateException invalid) { return false; }
    }

    public Map<String, Object> capabilities() {
        try { return capabilities(target()); }
        catch (IllegalStateException invalid) {
            var result = capabilities(null);
            result.put("message", invalid.getMessage());
            return result;
        }
    }

    Map<String, Object> capabilities(OcrModelRouting.Endpoint target) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", target != null);
        result.put("available", false);
        result.put("engine", ENGINE);
        result.put("profile", "");
        result.put("version", "");
        result.put("message", MISSING);
        if (target == null) return result;
        if (!target.label().isEmpty()) result.put("profileLabel", target.label());
        try {
            JsonNode body = request(target, "health", null, Duration.ofSeconds(2));
            if (!ENGINE.equals(text(body.get("engine"), 40, false))) throw invalid();
            String profile = body.path("profile").asText("");
            boolean compatible = PROFILE.equals(profile);
            boolean ready = body.path("ready").asBoolean(false) && compatible;
            result.put("profile", compatible ? profile : "unknown");
            result.put("version", text(body.get("version"), 100, false));
            result.put("available", ready);
            result.put("message", !compatible ? "扫描服务尚未升级到高精度模型" : ready ? "高精度扫描模型可用" : "高精度扫描模型正在加载");
        } catch (IllegalStateException unavailable) {
            result.put("message", "结构化 OCR 服务尚未就绪，请检查服务状态");
        }
        return result;
    }

    public Result recognize(byte[] png, Duration remaining) {
        return recognize(target(), png, remaining);
    }

    OcrModelRouting.Endpoint localTarget() {
        var endpoint = target();
        return endpoint != null && endpoint.isLocalSidecar("document-structure") ? endpoint : null;
    }

    Result recognize(OcrModelRouting.Endpoint target, byte[] png, Duration remaining) {
        if (target == null) throw new IllegalStateException(MISSING);
        if (png == null || png.length == 0 || png.length > 12 * 1024 * 1024)
            throw new IllegalArgumentException("结构化 OCR 图片为空或超过传输上限");
        if (remaining == null || remaining.isNegative() || remaining.isZero())
            throw new IllegalStateException("结构化 OCR 时间预算已耗尽");
        JsonNode body = null;
        try {
            body = request(target, "ocr", png, remaining.compareTo(PAGE_TIMEOUT) > 0 ? PAGE_TIMEOUT : remaining);
        } finally {
            if (usage != null) usage.recordResponse("高精度版面 OCR", target.label(),
                    target.model().isBlank() ? ENGINE : target.model(), body);
        }
        if (!ENGINE.equals(text(body.get("engine"), 40, false))) throw invalid();
        text(body.get("version"), 100, false);
        if (!PROFILE.equals(body.path("profile").asText("")))
            throw new IllegalStateException("扫描服务尚未升级到高精度模型，请更新结构化扫描服务");
        int width = positiveInt(body.get("width"), 10000);
        int height = positiveInt(body.get("height"), 10000);
        if ((long) width * height > 12_000_000) throw invalid();
        JsonNode entries = body.get("blocks");
        if (entries == null || !entries.isArray() || entries.size() > MAX_BLOCKS) throw invalid();
        List<Block> blocks = new ArrayList<>();
        for (JsonNode entry : entries) blocks.add(parseBlock(entry, width, height, true));
        List<String> warnings = new ArrayList<>();
        JsonNode notices = body.get("warnings");
        if (notices != null) {
            if (!notices.isArray() || notices.size() > 100) throw invalid();
            for (JsonNode item : notices) {
                String warning = text(item, 100, false);
                if (!warning.matches("pp_[a-z0-9_]+")) throw invalid();
                warnings.add(warning);
            }
        }
        return new Result(width, height, List.copyOf(blocks), List.copyOf(warnings));
    }

    static Block parseBlock(JsonNode entry, int width, int height, boolean requireTextConfidence) {
        if (!entry.isObject()) throw invalid();
        String type = text(entry.get("type"), 40, false);
        if (!Set.of("para", "heading", "table", "formula", "figure", "code", "markdown").contains(type)) throw invalid();
        boolean markdown = "markdown".equals(type);
        String content = text(entry.get("text"), 100000, true);
        if (markdown && (requireTextConfidence || content.isBlank() || unexpectedControls(content)
                || entry.size() != 3 || !entry.has("text") || !entry.has("rect"))) throw invalid();
        boolean code = "code".equals(type);
        String language = "";
        if (code) {
            if (content.isBlank() || unexpectedControls(content)
                    || entry.has("level") || entry.has("rows") || entry.has("latex")) throw invalid();
            JsonNode tag = entry.get("language");
            if (tag != null) {
                if (!tag.isTextual() || !tag.textValue().matches("[A-Za-z0-9_+\\-]{0,32}")) throw invalid();
                language = tag.textValue().toLowerCase(Locale.ROOT);
            }
        } else if (entry.has("language")) throw invalid();
        JsonNode box = entry.get("rect");
        if (box == null || !box.isArray() || box.size() != 4) throw invalid();
        double[] rect = new double[4];
        for (int i = 0; i < rect.length; i++) {
            JsonNode coordinate = box.get(i);
            if (!coordinate.isNumber()) throw invalid();
            rect[i] = coordinate.doubleValue();
            if (!Double.isFinite(rect[i]) || rect[i] < 0 || rect[i] > (i % 2 == 0 ? width : height))
                throw invalid();
        }
        if (rect[2] <= rect[0] || rect[3] <= rect[1]) throw invalid();
        JsonNode score = entry.get("confidence");
        Double confidence = null;
        if (score != null && !score.isNull()) {
            if (!score.isNumber() || !Double.isFinite(score.doubleValue()) || score.doubleValue() < 0
                    || score.doubleValue() > 1) throw invalid();
            confidence = score.doubleValue();
        }
        if (requireTextConfidence && confidence == null && Set.of("para", "heading", "code").contains(type)) throw invalid();
        int level = "heading".equals(type) ? positiveInt(entry.get("level"), 6) : 0;
        boolean table = "table".equals(type);
        List<List<String>> rows = table ? rows(entry.get("rows")) : List.of();
        if ((!table || requireTextConfidence) && (entry.has("headerRows") || entry.has("merges") || entry.has("caption")))
            throw invalid();
        int headerRows = entry.has("headerRows") ? integer(entry.get("headerRows"), 0, rows.size()) : 0;
        List<TableMerge> merges = entry.has("merges") ? merges(entry.get("merges"), rows, headerRows) : List.of();
        String caption = entry.has("caption") ? visibleText(entry.get("caption")) : null;
        String latex = "formula".equals(type) ? text(entry.get("latex"), 4096, true) : "";
        String questionText = null;
        if (entry.has("questionText")) {
            if (requireTextConfidence || !"figure".equals(type)) throw invalid();
            questionText = questionText(entry.get("questionText"));
        }
        return new Block(type, content, rect, confidence, level, rows, latex, language, questionText,
                headerRows, merges, caption);
    }

    static String questionText(JsonNode node) { return visibleText(node); }

    private static String visibleText(JsonNode node) {
        String value = text(node, 4000, false);
        if (unexpectedControls(value)) throw invalid();
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static boolean unexpectedControls(String text) {
        return text.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\n' && cp != '\r' && cp != '\t');
    }

    private static List<List<String>> rows(JsonNode rows) {
        if (rows == null || !rows.isArray() || rows.isEmpty() || rows.size() > 64) throw invalid();
        List<List<String>> result = new ArrayList<>();
        int columns = rows.get(0).size();
        if (columns < 1 || columns > 48) throw invalid();
        for (JsonNode row : rows) {
            if (!row.isArray() || row.size() != columns) throw invalid();
            List<String> cells = new ArrayList<>();
            for (JsonNode cell : row) cells.add(text(cell, 4096, true));
            result.add(List.copyOf(cells));
        }
        return List.copyOf(result);
    }

    private static List<TableMerge> merges(JsonNode entries, List<List<String>> rows, int headerRows) {
        int rowCount = rows.size();
        int columnCount = rows.getFirst().size();
        if (!entries.isArray() || entries.size() > rowCount * columnCount / 2) throw invalid();
        boolean[][] occupied = new boolean[rowCount][columnCount];
        List<TableMerge> result = new ArrayList<>();
        for (JsonNode entry : entries) {
            if (!entry.isObject() || entry.size() != 4) throw invalid();
            int row = integer(entry.get("row"), 0, rowCount - 1);
            int col = integer(entry.get("col"), 0, columnCount - 1);
            int rowspan = positiveInt(entry.get("rowspan"), rowCount - row);
            int colspan = positiveInt(entry.get("colspan"), columnCount - col);
            if (rowspan * colspan < 2 || (row < headerRows && row + rowspan > headerRows)) throw invalid();
            for (int r = row; r < row + rowspan; r++) {
                for (int c = col; c < col + colspan; c++) {
                    boolean origin = r == row && c == col;
                    if (occupied[r][c] || (!origin && !rows.get(r).get(c).isEmpty())) throw invalid();
                    occupied[r][c] = true;
                }
            }
            result.add(new TableMerge(row, col, rowspan, colspan));
        }
        return List.copyOf(result);
    }

    private JsonNode request(OcrModelRouting.Endpoint target, String endpoint, byte[] png, Duration timeout) {
        var builder = HttpRequest.newBuilder(target.base().resolve(endpoint)).timeout(timeout).header("Accept", "application/json");
        target.authenticate(builder);
        if (png == null) builder.GET();
        else builder.header("Content-Type", "image/png").POST(HttpRequest.BodyPublishers.ofByteArray(png));
        var pending = http.sendAsync(builder.build(), response -> new LimitedBody());
        try {
            var response = pending.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200)
                throw new IllegalStateException("结构化 OCR 服务返回 HTTP " + response.statusCode());
            JsonNode body = json.readTree(response.body());
            if (body == null || !body.isObject()) throw invalid();
            return body;
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("结构化 OCR 请求已中断");
        } catch (IllegalStateException rejected) {
            throw rejected;
        } catch (Exception failed) {
            pending.cancel(true);
            throw new IllegalStateException("结构化 OCR 请求失败、超时或响应超限");
        }
    }

    private static int positiveInt(JsonNode value, int maximum) {
        return integer(value, 1, maximum);
    }

    private static int integer(JsonNode value, int minimum, int maximum) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < minimum || value.intValue() > maximum) throw invalid();
        return value.intValue();
    }

    private static String text(JsonNode value, int maximum, boolean allowEmpty) {
        if (allowEmpty && (value == null || value.isNull())) return "";
        if (value == null || !value.isTextual() || value.textValue().length() > maximum
                || (!allowEmpty && value.textValue().isBlank())) throw invalid();
        return value.textValue();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("结构化 OCR 响应结构、坐标或置信度无效");
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                if ((long) bytes.size() + item.remaining() > MAX_BYTES) {
                    subscription.cancel();
                    body.completeExceptionally(invalid());
                    return;
                }
                byte[] next = new byte[item.remaining()];
                item.get(next);
                bytes.writeBytes(next);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
