package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.LinkReferenceDefinition;
import org.commonmark.node.Node;
import org.commonmark.node.SourceSpan;
import org.commonmark.node.Text;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Adapts DeepSeek's per-page rich-layout output to LearnHub's document and crop coordinates. */
final class DocumentDeepSeekOcrPages {
    private static final String PIPE = "[｜|]";
    private static final Pattern REGION = Pattern.compile("<" + PIPE + "ref" + PIPE + ">([^<\\r\\n]{1,160})<" + PIPE
            + "/ref" + PIPE + ">\\s*<" + PIPE + "(box|det)" + PIPE + ">([^<>]{1,4096})<" + PIPE + "/\\2" + PIPE + ">");
    private static final Pattern PROVIDER_TAG = Pattern.compile("<" + PIPE + "/?(?:ref|box|det)" + PIPE + ">");
    private static final Pattern MODEL_TOKEN = Pattern.compile("<" + PIPE + "/?(?:grounding|endoftext|(?:begin|end)[_▁]of[_▁]sentence)" + PIPE + ">");
    private static final Pattern HTML_TAG = Pattern.compile(
            "(?i)<(/?)([A-Za-z][A-Za-z0-9:_-]*)(?=[\\s/>])((?:[^<>\"']+|\"[^<>\"]*\"|'[^<>']*')*+)>");
    private static final Pattern HTML_START_OR_IMAGE = Pattern.compile("(?i)<(?:/?[a-z][a-z0-9:_-]*(?=[\\s/>])|[!?])"
            + "|(?:!|&#0*33;?|&#x0*21;?|&excl;)(?:\\[|&#0*91;?|&#x0*5b;?|&lbrack;|&lsqb;)");
    private static final Pattern CELL_SPAN = Pattern.compile("(?i)\\s+(rowspan|colspan)\\s*=\\s*"
            + "(?:\"([1-9]\\d{0,2})\"|'([1-9]\\d{0,2})'|([1-9]\\d{0,2})(?=\\s|/|$))");
    private static final Pattern FOOTNOTE_REFERENCE = Pattern.compile("\\[\\^[^\\]\\s]+\\]");
    private static final Pattern URL_SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+");
    private static final Pattern CODE_FENCE = Pattern.compile(" {0,3}(?:`{3,}|~{3,})");
    private static final Pattern TABLE = Pattern.compile("(?i)<(/?)table(?=[\\s>])[^>]*>");
    private static final Pattern DISPLAY_MATH = Pattern.compile("(?m)^[ \\t]*(\\$\\$|\\\\\\[)");
    private static final Set<String> FIGURES = Set.of("image", "figure", "picture", "chart");
    private static final Set<String> FORMULAS = Set.of("equation", "equations", "formula", "display formula", "display_formula", "isolated_formula");
    private static final Set<String> CODES = Set.of("algorithm", "code", "code block", "code_block", "codeblock");
    private static final Set<String> LAYOUT_LABELS = Set.of("title", "heading", "sub_title", "text", "paragraph", "table",
            "list", "caption", "table_caption", "image_caption", "figure_caption", "footnote", "header", "footer",
            "page_number", "page number", "page-footnote", "discard", "aside_text", "ref_text");
    private static final Set<String> GENERIC_ALT = Set.of("", "image", "figure", "original image", "图片", "插图", "原图");
    private static final Set<String> TABLE_HTML = Set.of("table", "thead", "tbody", "tfoot", "tr", "td", "th",
            "caption", "colgroup", "col", "br", "strong", "b", "em", "i", "code", "sub", "sup");
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Parser MARKDOWN = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();
    private static final int MAX_BOXES = 64;

    private DocumentDeepSeekOcrPages() { }

    record Parsed(DocumentIngestionService.Page page, boolean layoutWarning) { }
    private record Layout(String ref, String label, List<double[]> rectangles, boolean invalid) { }
    private record Edit(int start, int end, String replacement) { }
    private record Markdown(String value, boolean layoutWarning) { }

    static Parsed parse(int number, double width, double height, String unit, String raw, boolean truncated) {
        if (number < 1 || !Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0)
            throw new IllegalArgumentException("DeepSeek OCR 原件页尺寸无效");
        String text = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n');
        var page = new PageBuilder(number, width, height, truncated);
        BitSet literal = literalSpans(MARKDOWN.parse(withInlineFencesSeparated(text)));
        Matcher marker = REGION.matcher(text);
        Layout current = null;
        int start = 0;
        while (marker.find()) {
            if (literal.get(marker.start())) continue;
            page.add(current, text.substring(start, marker.start()));
            current = layout(marker.group(1), marker.group(3), width, height);
            start = marker.end();
        }
        page.add(current, text.substring(start));
        return new Parsed(new DocumentIngestionService.Page(number, width, height, unit, "deepseek_ocr",
                List.copyOf(page.blocks)), page.layoutWarning || page.blocks.isEmpty());
    }

    private static String withInlineFencesSeparated(String input) {
        StringBuilder separated = null;
        Matcher region = REGION.matcher(input);
        Matcher fence = CODE_FENCE.matcher(input);
        while (region.find()) {
            if (!fence.region(region.end(), input.length()).lookingAt()) continue;
            // A code fence starts a Markdown block even if the provider writes it on the marker line.
            // Keep the source offsets used to distinguish literal occurrences of provider tokens in code.
            if (separated == null) separated = new StringBuilder(input);
            separated.setCharAt(region.end() - 1, '\n');
        }
        return separated == null ? input : separated.toString();
    }

    private static Layout layout(String ref, String literal, double width, double height) {
        String label = ref.strip().toLowerCase(Locale.ROOT);
        List<double[]> rectangles = new ArrayList<>();
        boolean invalid = false;
        try {
            JsonNode items = JSON.readTree(literal);
            if (!items.isArray() || items.isEmpty() || items.size() > MAX_BOXES) invalid = true;
            else for (JsonNode item : items) {
                double[] rect = rectangle(item, width, height);
                if (rect == null) invalid = true;
                else rectangles.add(rect);
            }
        } catch (IOException invalidJson) { invalid = true; }
        return new Layout(ref.strip(), label, List.copyOf(rectangles), invalid);
    }

    private static double[] rectangle(JsonNode coordinates, double width, double height) {
        if (!coordinates.isArray() || coordinates.size() != 4) return null;
        double[] rect = new double[4];
        for (int i = 0; i < rect.length; i++) {
            JsonNode coordinate = coordinates.get(i);
            if (!coordinate.isNumber()) return null;
            double value = coordinate.doubleValue();
            if (!Double.isFinite(value) || value < 0 || value > 1000) return null;
            rect[i] = value / 1000 * (i % 2 == 0 ? width : height);
        }
        return rect[0] < rect[2] && rect[1] < rect[3] ? rect : null;
    }

    private static double[] bounds(List<double[]> rectangles) {
        if (rectangles.isEmpty()) return null;
        var result = rectangles.getFirst().clone();
        for (double[] rect : rectangles) {
            result[0] = Math.min(result[0], rect[0]);
            result[1] = Math.min(result[1], rect[1]);
            result[2] = Math.max(result[2], rect[2]);
            result[3] = Math.max(result[3], rect[3]);
        }
        return result;
    }

    private static BitSet literalSpans(Node root) {
        var protectedOffsets = new BitSet();
        root.accept(new AbstractVisitor() {
            @Override public void visit(FencedCodeBlock block) { protect(block); }
            @Override public void visit(IndentedCodeBlock block) { protect(block); }
            @Override public void visit(Code code) { protect(code); }
            private void protect(Node node) {
                for (SourceSpan span : node.getSourceSpans())
                    protectedOffsets.set(span.getInputIndex(), span.getInputIndex() + span.getLength());
            }
        });
        return protectedOffsets;
    }

    private static Markdown sanitize(String input) {
        Node root = MARKDOWN.parse(input);
        BitSet literal = literalSpans(root);
        var edits = new ArrayList<Edit>();
        var resourceOffsets = new BitSet();
        var openFences = new ArrayList<FencedCodeBlock>();
        root.accept(new AbstractVisitor() {
            @Override public void visit(Image image) {
                String alt = labelText(image);
                replaceNode(image, GENERIC_ALT.contains(alt.toLowerCase(Locale.ROOT)) ? "" : alt);
            }
            @Override public void visit(Link link) {
                String destination = link.getDestination();
                if (safeLink(destination) || footnoteReference(link, input)) {
                    var spans = link.getSourceSpans();
                    if (spans.size() == 1 && input.charAt(spans.getFirst().getInputIndex()) == '<') {
                        SourceSpan span = spans.getFirst();
                        resourceOffsets.set(span.getInputIndex(), span.getInputIndex() + span.getLength());
                    }
                    visitChildren(link);
                } else replaceNode(link, labelText(link));
            }
            @Override public void visit(LinkReferenceDefinition reference) {
                String destination = reference.getDestination();
                if (!safeLink(destination) && (!reference.getLabel().startsWith("^") || URL_SCHEME.matcher(destination).find()))
                    replaceNode(reference, "");
            }
            @Override public void visit(FencedCodeBlock code) {
                if (code.getClosingFenceLength() == null && !code.getSourceSpans().isEmpty()) openFences.add(code);
            }
            private void replaceNode(Node node, String label) {
                var spans = node.getSourceSpans();
                if (spans.isEmpty()) return;
                var last = spans.getLast();
                int start = spans.getFirst().getInputIndex();
                int end = last.getInputIndex() + last.getLength();
                edits.add(new Edit(start, end, DocumentMarkdownWriter.inlineText(label)));
                resourceOffsets.set(start, end);
            }
        });
        var protectedMarkup = (BitSet) literal.clone();
        protectedMarkup.or(resourceOffsets);
        boolean brokenTable = protectHtml(input, protectedMarkup, edits);
        addEdits(edits, input, MODEL_TOKEN, protectedMarkup, "");
        boolean brokenProviderTags = addEdits(edits, input, PROVIDER_TAG, protectedMarkup, "");
        Matcher missingResources = HTML_START_OR_IMAGE.matcher(input);
        while (missingResources.find()) {
            if (protectedMarkup.get(missingResources.start())) continue;
            int start = missingResources.start();
            if (input.charAt(start) == '<') edits.add(new Edit(start, start + 1, "&lt;"));
            else edits.add(new Edit(start, missingResources.end(), "［"));
        }
        for (FencedCodeBlock code : openFences) {
            var first = code.getSourceSpans().getFirst();
            var last = code.getSourceSpans().getLast();
            int lineStart = input.lastIndexOf('\n', first.getInputIndex() - 1) + 1;
            String prefix = input.substring(lineStart, first.getInputIndex()).replaceAll("[^ \\t>]", " ");
            int end = last.getInputIndex() + last.getLength();
            edits.add(new Edit(end, end, "\n" + prefix + code.getFenceCharacter().repeat(code.getOpeningFenceLength())));
        }
        boolean brokenMath = protectMath(input, literal, edits);
        edits.sort(Comparator.comparingInt(Edit::start).thenComparing(Comparator.comparingInt(Edit::end).reversed()));
        var sanitized = new StringBuilder();
        int cursor = 0;
        for (var edit : edits) {
            if (edit.start() < cursor) continue;
            sanitized.append(input, cursor, edit.start()).append(edit.replacement());
            cursor = edit.end();
        }
        sanitized.append(input, cursor, input.length());
        return new Markdown(DocumentMarkdownWriter.safeMarkdown(sanitized.toString()),
                brokenProviderTags || !openFences.isEmpty() || brokenTable || brokenMath);
    }

    private static boolean addEdits(List<Edit> edits, String input, Pattern pattern, BitSet protectedMarkup, String replacement) {
        Matcher matcher = pattern.matcher(input);
        boolean found = false;
        while (matcher.find()) {
            if (protectedMarkup.get(matcher.start())) continue;
            edits.add(new Edit(matcher.start(), matcher.end(), replacement));
            protectedMarkup.set(matcher.start(), matcher.end());
            found = true;
        }
        return found;
    }

    private static boolean protectHtml(String input, BitSet protectedMarkup, List<Edit> edits) {
        Matcher tags = HTML_TAG.matcher(input);
        List<Integer> openings = new ArrayList<>();
        while (tags.find()) {
            if (protectedMarkup.get(tags.start())) continue;
            String name = tags.group(2).toLowerCase(Locale.ROOT);
            boolean closing = !tags.group(1).isEmpty();
            if ("table".equals(name)) {
                if (!closing) openings.add(edits.size());
                else if (!openings.isEmpty()) openings.removeLast();
            }
            String replacement = TABLE_HTML.contains(name)
                    ? "<" + tags.group(1) + name + cellSpans(name, closing, tags.group(3)) + ">" : "";
            edits.add(new Edit(tags.start(), tags.end(), replacement));
            protectedMarkup.set(tags.start(), tags.end());
        }
        for (int index : openings) {
            Edit opening = edits.get(index);
            edits.set(index, new Edit(opening.start(), opening.end(), "&lt;table&gt;"));
        }
        return !openings.isEmpty();
    }

    private static String cellSpans(String name, boolean closing, String attributes) {
        if (closing || !("td".equals(name) || "th".equals(name))) return "";
        String row = "", col = "";
        Matcher span = CELL_SPAN.matcher(attributes);
        while (span.find()) {
            String value = span.group(2) != null ? span.group(2) : span.group(3) != null ? span.group(3) : span.group(4);
            if ("rowspan".equalsIgnoreCase(span.group(1))) row = " rowspan=\"" + value + "\"";
            else col = " colspan=\"" + value + "\"";
        }
        return row + col;
    }

    private static String labelText(Node node) {
        var label = new StringBuilder();
        node.accept(new AbstractVisitor() {
            @Override public void visit(Text text) { label.append(text.getLiteral()); }
            @Override public void visit(Code code) { label.append(code.getLiteral()); }
        });
        return label.toString().strip();
    }

    private static boolean safeLink(String destination) {
        if (destination.isEmpty() || destination.length() > 2048
                || destination.codePoints().anyMatch(cp -> cp <= 32 || cp == 127 || cp == '\\')) return false;
        if (destination.startsWith("#")) return true;
        try {
            URI uri = URI.create(destination);
            return uri.getHost() != null && uri.getUserInfo() == null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean footnoteReference(Link link, String input) {
        if (URL_SCHEME.matcher(link.getDestination()).find() || link.getSourceSpans().size() != 1) return false;
        SourceSpan span = link.getSourceSpans().getFirst();
        return FOOTNOTE_REFERENCE.matcher(input).region(span.getInputIndex(), span.getInputIndex() + span.getLength()).matches();
    }

    private static boolean protectMath(String input, BitSet literal, List<Edit> edits) {
        Matcher opening = DISPLAY_MATH.matcher(input);
        int next = 0;
        boolean unclosed = false;
        int lastBracket = input.lastIndexOf("\\]");
        while (lastBracket >= 0 && literal.get(lastBracket)) lastBracket = input.lastIndexOf("\\]", lastBracket - 1);
        while (opening.find(next)) {
            int start = opening.start(1);
            next = opening.end(1);
            if (literal.get(start)) continue;
            String close = opening.group(1).equals("$$") ? "$$" : "\\]";
            int end = close.equals("\\]") && next > lastBracket ? -1 : input.indexOf(close, next);
            while (end >= 0 && literal.get(end)) end = input.indexOf(close, end + close.length());
            if (end >= 0) next = end + close.length();
            else {
                edits.add(new Edit(start, next, opening.group(1).equals("$$") ? "\\$\\$" : "\\\\\\["));
                unclosed = true;
            }
        }
        return unclosed;
    }

    private static String validLatex(String source) {
        String latex = source.strip();
        if (latex.startsWith("$$") && latex.endsWith("$$") && latex.length() > 4
                || latex.startsWith("\\[") && latex.endsWith("\\]") && latex.length() > 4
                || latex.startsWith("\\(") && latex.endsWith("\\)") && latex.length() > 4)
            latex = latex.substring(2, latex.length() - 2).strip();
        try {
            FormulaRecognitionService.validateLatex(latex);
            return latex;
        } catch (IllegalStateException invalid) {
            return null;
        }
    }

    private static String trimBlankLines(String input) {
        int start = 0, end = input.length();
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\n') start = i + 1;
            else if (c != ' ' && c != '\t') break;
        }
        for (int i = end - 1; i >= start; i--) {
            char c = input.charAt(i);
            if (c == '\n') end = i;
            else if (c != ' ' && c != '\t') break;
        }
        return input.substring(start, end);
    }

    private static final class PageBuilder {
        private final int number;
        private final double width;
        private final double height;
        private final boolean truncated;
        private final List<DocumentIngestionService.Block> blocks = new ArrayList<>();
        private boolean layoutWarning;

        PageBuilder(int number, double width, double height, boolean truncated) {
            this.number = number;
            this.width = width;
            this.height = height;
            this.truncated = truncated;
            layoutWarning = truncated;
        }

        void add(Layout layout, String content) {
            String raw = trimBlankLines(content);
            String label = layout == null ? "" : layout.label();
            boolean figure = FIGURES.contains(label);
            if (layout != null && layout.invalid()) layoutWarning = true;
            if (figure) {
                if (layout.rectangles().isEmpty()) addBlock("figure", "", "", null, "non_text", 0, null, null, null);
                else for (double[] rect : layout.rectangles())
                    addBlock("figure", "", "", rect, "non_text", 0, null, null, null);
            }

            if (raw.isBlank() && layout != null && !figure && !FORMULAS.contains(label) && !CODES.contains(label)
                    && !LAYOUT_LABELS.contains(label)) raw = DocumentMarkdownWriter.inlineText(layout.ref());
            double[] rect = layout == null || figure || layout.invalid() ? null : bounds(layout.rectangles());
            if (FORMULAS.contains(label)) {
                String source = MODEL_TOKEN.matcher(raw).replaceAll("");
                var snippet = DocumentCodeFromFormula.detect(source, source);
                if (snippet == null) {
                    addBlock("formula", raw, "", rect, "non_text", 0, validLatex(source), "needs_review", null);
                } else {
                    String code = snippet.code();
                    addBlock("code", code, code, rect, DocumentIngestionService.quality(code, null, true), 0,
                            null, null, DocumentMarkdownWriter.fenced(code, snippet.language()));
                }
                return;
            }
            if (raw.isBlank()) return;
            int level = 0;
            String type = "markdown";
            String markdown = raw;
            Matcher heading = HEADING.matcher(raw);
            if (heading.find()) { level = heading.group(1).length(); type = "heading"; }
            else if (Set.of("title", "heading", "sub_title").contains(label) && raw.lines().count() == 1) {
                type = "heading";
                level = "title".equals(label) ? 1 : 2;
                markdown = "#".repeat(level) + " " + raw;
            } else if (CODES.contains(label)) {
                type = "code";
                if (!(MARKDOWN.parse(raw).getFirstChild() instanceof FencedCodeBlock))
                    markdown = DocumentMarkdownWriter.fenced(raw, "");
            } else if ("table".equals(label) || TABLE.matcher(raw.stripLeading()).lookingAt()) type = "table";

            var safe = sanitize(markdown);
            if (safe.layoutWarning()) layoutWarning = true;
            markdown = safe.value();
            if (markdown.isBlank()) return;
            if (layout == null) layoutWarning = true;
            String clean = DocumentMarkdownWriter.projectForIndex(markdown);
            String quality = DocumentIngestionService.quality(clean, null);
            if ("empty".equals(quality) && !clean.isBlank() && "code".equals(type)) quality = "accepted";
            addBlock(type, raw, clean, rect, quality, level, null, null, markdown);
        }

        private void addBlock(String type, String raw, String clean, double[] rect, String quality, int level,
                              String latex, String latexStatus, String markdown) {
            if (truncated) quality = "deepseek_ocr_truncated";
            boolean indexed = "accepted".equals(quality);
            blocks.add(new DocumentIngestionService.Block("p" + number + "-b" + (blocks.size() + 1), type, raw, clean,
                    number, rect, width, height, null, quality, indexed, -1, -1, level, null, latex,
                    latexStatus, latexStatus == null ? null : "DeepSeek OCR 转写待核对", markdown, -1, -1));
        }
    }
}
