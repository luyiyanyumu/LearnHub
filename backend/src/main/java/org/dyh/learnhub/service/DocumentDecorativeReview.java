package org.dyh.learnhub.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.SourceSpan;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;

/** Resolve duplicate OCR fragments whose original image is verified and visible in the reader. */
final class DocumentDecorativeReview {
    static final String QUALITY = "review_decorative";
    static final String ORIGINAL_IMAGE_FRAGMENT = "review_in_original_image";
    static final String SCAN_ARTIFACT = "review_scan_artifact";
    static final int MAX_RESPONSE_CHARS = 4096;
    private static final Set<String> RASTER_EXTENSIONS = Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp", "gif", "webp");
    private static final Set<String> FIGURE_QUALITIES = Set.of("accepted", "recognized", "legacy", "non_text");
    private static final Set<String> IMAGE_ONLY_QUALITIES = Set.of("empty", "vision_unavailable", "vision_uncertain", "pending", "failed");
    private static final Set<String> FRAGMENT_TYPES = Set.of("para", "paragraph", "text");
    private static final Set<String> CLOSE_GLYPHS = Set.of("×", "✕", "✖");
    private static final Set<String> PROTECTED_TYPES = Set.of("formula", "table", "code", "codeblock", "heading", "title", "caption");
    private static final Set<String> KINDS = Set.of("word_cloud", "logo", "cover_design");
    private static final Pattern IMAGE_TAG = Pattern.compile(
            "<img src=\"assets/[a-f0-9]{64}\\.png\"(?: width=\"[1-9][0-9]*\")?(?: height=\"[1-9][0-9]*\")? alt=\"原图\">");
    private static final String PROVENANCE_PREFIX = "已归入装饰原图：";
    private static final Pattern PROVENANCE = Pattern.compile(Pattern.quote(PROVENANCE_PREFIX)
            + "(assets/[a-f0-9]{64}\\.png)（(word_cloud|logo|cover_design)，[^\\p{Cntrl}]+）");
    private static final ObjectReader JSON = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Parser MARKDOWN = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();

    private DocumentDecorativeReview() { }

    record Evidence(int page, String figureBlockId, String response) { }
    record Candidate(int page, Block figure) { }
    record Outcome(int page, String figureBlockId, String status, int resolved) { }
    record Applied(Extraction extraction, List<Outcome> items, int resolved) { }
    record PreviousDecision(String asset, String response) { }
    private record Key(int page, String id) { }
    private record Range(int start, int end) { }
    private record Group(Candidate candidate, List<Block> fragments) { }
    private record Resolution(String quality, String message) { }
    private enum ReviewScope { DECORATIVE, SINGLE_DIGIT, ORIGINAL }

    static List<Candidate> candidates(Extraction input, String ext, Predicate<Block> verifiedAsset) {
        return candidates(input, ext, verifiedAsset, (page, id) -> true);
    }

    static List<Candidate> candidates(Extraction input, String ext, Predicate<Block> verifiedAsset,
                                      BiPredicate<Integer, String> requested) {
        return groups(input, ext, verifiedAsset, requested, ReviewScope.DECORATIVE).values().stream().map(Group::candidate).toList();
    }

    static List<Candidate> singleDigitCandidates(Extraction input, String ext, Predicate<Block> verifiedAsset) {
        return groups(input, ext, verifiedAsset, (page, id) -> true, ReviewScope.SINGLE_DIGIT)
                .values().stream().map(Group::candidate).toList();
    }

    static Applied apply(Extraction input, String ext, Predicate<Block> verifiedAsset, Collection<Evidence> results) {
        return apply(input, ext, verifiedAsset, results, ReviewScope.DECORATIVE);
    }

    static Applied applySingleDigits(Extraction input, String ext, Predicate<Block> verifiedAsset, Collection<Evidence> results) {
        return apply(input, ext, verifiedAsset, results, ReviewScope.SINGLE_DIGIT);
    }

    private static Applied apply(Extraction input, String ext, Predicate<Block> verifiedAsset, Collection<Evidence> results,
                                 ReviewScope scope) {
        var requested = new LinkedHashMap<Key, Evidence>();
        for (var result : results) {
            var key = new Key(result.page(), result.figureBlockId());
            if (requested.putIfAbsent(key, result) != null)
                throw new IllegalArgumentException("同一原图不能重复提交核对");
        }
        var groups = groups(input, ext, verifiedAsset, (page, id) -> requested.containsKey(new Key(page, id)), scope);
        var decisions = new IdentityHashMap<Block, Resolution>();
        var outcomes = new ArrayList<Outcome>();
        for (var entry : requested.entrySet()) {
            Key key = entry.getKey();
            Group group = groups.get(key);
            String kind = decorativeKind(entry.getValue().response());
            if (group == null || kind == null) {
                outcomes.add(new Outcome(key.page(), key.id(), group == null ? "ineligible" : "held", 0));
                continue;
            }
            Block figure = group.candidate().figure();
            var resolution = new Resolution(QUALITY, PROVENANCE_PREFIX + figure.src() + "（" + kind + "，" + figure.id() + "）");
            int resolved = 0;
            for (var fragment : group.fragments()) {
                if (literalSingleDigit(fragment) && !"word_cloud".equals(kind)) continue;
                decisions.put(fragment, resolution);
                resolved++;
            }
            outcomes.add(new Outcome(key.page(), key.id(), resolved > 0 ? "resolved" : "held", resolved));
        }
        if (decisions.isEmpty()) return new Applied(input, List.copyOf(outcomes), 0);
        return new Applied(project(input, decisions), List.copyOf(outcomes), decisions.size());
    }

    static Applied retainInOriginalImages(Extraction input, String ext, Predicate<Block> verifiedAsset) {
        var groups = groups(input, ext, verifiedAsset, (page, id) -> true, ReviewScope.ORIGINAL);
        var decisions = new IdentityHashMap<Block, Resolution>();
        var outcomes = new ArrayList<Outcome>();
        for (var group : groups.values()) {
            var figure = group.candidate().figure();
            var resolution = new Resolution(ORIGINAL_IMAGE_FRAGMENT, "已随原图保留：" + figure.src() + "（" + figure.id() + "）");
            for (var fragment : group.fragments()) decisions.put(fragment, resolution);
            outcomes.add(new Outcome(figure.page(), figure.id(), "resolved", group.fragments().size()));
        }
        if (decisions.isEmpty()) return new Applied(input, List.of(), 0);
        return new Applied(project(input, decisions), List.copyOf(outcomes), decisions.size());
    }

    static Extraction discardScanArtifacts(Extraction input, Set<Block> verifiedBlankStrips) {
        if (verifiedBlankStrips.isEmpty() || input.markdown() == null || input.markdown().isEmpty()) return input;
        var decisions = new IdentityHashMap<Block, Resolution>();
        var resolution = new Resolution(SCAN_ARTIFACT, "原文区域无可辨认字符");
        Set<Integer> pageNumbers = new HashSet<>(), duplicatePages = new HashSet<>();
        for (var page : input.pages()) if (!pageNumbers.add(page.page())) duplicatePages.add(page.page());
        for (var page : input.pages()) {
            if (duplicatePages.contains(page.page())) continue;
            Set<String> ids = new HashSet<>(), duplicates = new HashSet<>();
            for (var block : page.blocks()) if (!ids.add(block.id())) duplicates.add(block.id());
            for (var block : page.blocks()) {
                String type = String.valueOf(block.type());
                if (verifiedBlankStrips.contains(block) && ("heading".equals(type) || type.matches("heading[1-6]"))
                        && validId(block.id()) && !duplicates.contains(block.id()) && uncertainTextBlock(page, block)
                        && exactRange(input.markdown(), block)) decisions.put(block, resolution);
            }
        }
        return decisions.isEmpty() ? input : project(input, decisions);
    }

    static String decorativeKind(String response) {
        if (response == null || response.length() > MAX_RESPONSE_CHARS) return null;
        try {
            var object = JSON.readTree(response);
            if (object == null || !object.isObject() || object.size() != 4
                    || !"decoration".equals(object.path("role").textValue())
                    || !"high".equals(object.path("certainty").textValue())
                    || !object.path("hasMeaningfulContent").isBoolean()
                    || object.path("hasMeaningfulContent").booleanValue()) return null;
            String kind = object.path("kind").asText("");
            return KINDS.contains(kind) ? kind : null;
        } catch (JsonProcessingException invalid) { return null; }
    }

    static PreviousDecision previousDecision(Block fragment) {
        if (!QUALITY.equals(fragment.quality()) || fragment.latexMessage() == null) return null;
        var source = PROVENANCE.matcher(fragment.latexMessage());
        if (!source.matches()) return null;
        return new PreviousDecision(source.group(1), "{\"role\":\"decoration\",\"kind\":\"" + source.group(2)
                + "\",\"certainty\":\"high\",\"hasMeaningfulContent\":false}");
    }

    private static Map<Key, Group> groups(Extraction input, String ext, Predicate<Block> verifiedAsset,
                                          BiPredicate<Integer, String> requested, ReviewScope scope) {
        if (input.markdown() == null || input.markdown().isEmpty()) return Map.of();
        boolean standaloneOnly = scope == ReviewScope.ORIGINAL;
        String format = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        var pageNumbers = new HashSet<Integer>();
        var duplicatePages = new HashSet<Integer>();
        for (var page : input.pages()) if (!pageNumbers.add(page.page())) duplicatePages.add(page.page());
        var possible = new LinkedHashMap<Key, Group>();
        for (var page : input.pages()) {
            if (duplicatePages.contains(page.page()) || !physicalPage(page, format)
                    || !DocumentIngestionService.isCompletedPage(page)) continue;
            var owners = page.blocks().stream().filter(DocumentBlockReview::isFigure).filter(block -> bounded(page, block)).toList();
            if (owners.isEmpty()) continue;
            var ids = new HashSet<String>();
            var duplicates = new HashSet<String>();
            for (var block : page.blocks()) if (!ids.add(block.id())) duplicates.add(block.id());
            for (var block : page.blocks()) {
                boolean closeGlyph = standaloneOnly && literalCloseGlyph(block);
                boolean singleDigit = !standaloneOnly && literalSingleDigit(block);
                if ((scope == ReviewScope.SINGLE_DIGIT && !singleDigit) || duplicates.contains(block.id())
                        || !fragment(input.markdown(), page, block, closeGlyph || singleDigit)) continue;
                Block owner = uniqueOwner(page, block, owners);
                if (owner == null || duplicates.contains(owner.id()) || !approvedFigure(input.markdown(), owner, standaloneOnly || singleDigit)
                        || (standaloneOnly || singleDigit) && !standaloneRegion(page, owner)) continue;
                if (closeGlyph && !closeButtonPosition(page, block, owner)) continue;
                if (singleDigit && !singleDigitLocation(page, block, owner)) continue;
                if (!requested.test(page.page(), owner.id())) continue;
                var key = new Key(page.page(), owner.id());
                possible.computeIfAbsent(key, ignored -> new Group(new Candidate(page.page(), owner), new ArrayList<>()))
                        .fragments().add(block);
            }
        }
        if (possible.isEmpty()) return Map.of();
        var visible = visibleImageRanges(input.markdown());
        possible.values().removeIf(group -> {
            var figure = group.candidate().figure();
            return !visible.contains(new Range(figure.markdownStart(), figure.markdownEnd())) || !verifiedAsset.test(figure);
        });
        return possible;
    }

    private static boolean physicalPage(Page page, String ext) {
        return page.page() > 0 && Double.isFinite(page.width()) && Double.isFinite(page.height())
                && page.width() > 0 && page.height() > 0 && ("pdf".equals(ext) && "pt".equals(page.coordinateUnit())
                || RASTER_EXTENSIONS.contains(ext) && "px".equals(page.coordinateUnit()));
    }

    private static boolean bounded(Page page, Block block) {
        double[] r = block.rect();
        return block.page() == page.page() && r != null && r.length == 4
                && Double.isFinite(r[0]) && Double.isFinite(r[1]) && Double.isFinite(r[2]) && Double.isFinite(r[3])
                && r[0] >= 0 && r[1] >= 0 && r[2] <= page.width() && r[3] <= page.height()
                && r[2] > r[0] && r[3] > r[1];
    }

    static boolean standaloneRegion(Page page, Block block) {
        if (!bounded(page, block) || ("p" + page.page() + "-media").equals(block.id())) return false;
        double[] r = block.rect();
        return (r[2] - r[0]) / page.width() * (r[3] - r[1]) / page.height() < 0.8;
    }

    private static boolean fragment(String markdown, Page page, Block block, boolean standaloneGlyph) {
        if (!validId(block.id()) || !FRAGMENT_TYPES.contains(String.valueOf(block.type())) || !uncertainTextBlock(page, block)) return false;
        String text = block.cleanText() == null || block.cleanText().isBlank() ? block.rawText() : block.cleanText();
        return (standaloneGlyph || DocumentBatchReviewDecision.eligibleDecorativeFragment(text)
                && (block.rawText() == null || block.rawText().isBlank() || DocumentBatchReviewDecision.eligibleDecorativeFragment(block.rawText())))
                && (exactRange(markdown, block) && (standaloneGlyph || DocumentBatchReviewDecision.eligibleDecorativeFragment(block.markdown()))
                || block.markdownStart() == -1 && block.markdownEnd() == -1
                && (block.markdown() == null || block.markdown().isEmpty()));
    }

    private static boolean uncertainTextBlock(Page page, Block block) {
        return "low_confidence".equals(block.quality()) && !block.indexed() && block.start() == -1 && block.end() == -1
                && block.src() == null && block.latex() == null && block.latexStatus() == null
                && !DocumentBlockReview.hasLocalScanDecision(block) && !hasQuestion(block) && bounded(page, block);
    }

    private static boolean literalSingleDigit(Block block) {
        String candidate = block.cleanText() == null || block.cleanText().isBlank() ? block.rawText() : block.cleanText();
        if (candidate == null) return false;
        String digit = candidate.strip();
        return digit.codePointCount(0, digit.length()) == 1 && Character.isDigit(digit.codePointAt(0))
                && sameGlyphOrBlank(block.rawText(), digit) && sameGlyphOrBlank(block.markdown(), digit);
    }

    private static boolean singleDigitLocation(Page page, Block block, Block owner) {
        return contains(owner.rect(), block.rect(), 0)
                && page.blocks().stream().noneMatch(other -> other != owner && other != block && bounded(page, other)
                && overlaps(block.rect(), other.rect()) && (DocumentBlockReview.isFigure(other) || isProtectedContent(other)
                || other.indexed() && !contains(owner.rect(), other.rect(), 0)));
    }

    private static boolean isProtectedContent(Block block) {
        String type = String.valueOf(block.type());
        return PROTECTED_TYPES.contains(type) || type.matches("heading[1-6]") || block.latex() != null || block.latexStatus() != null;
    }

    private static boolean literalCloseGlyph(Block block) {
        String candidate = block.cleanText() == null || block.cleanText().isBlank() ? block.rawText() : block.cleanText();
        if (candidate == null || !CLOSE_GLYPHS.contains(candidate.strip())) return false;
        String glyph = candidate.strip();
        return sameGlyphOrBlank(block.rawText(), glyph) && sameGlyphOrBlank(block.markdown(), glyph);
    }

    private static boolean sameGlyphOrBlank(String candidate, String glyph) {
        return candidate == null || candidate.isBlank() || glyph.equals(candidate.strip());
    }

    private static boolean closeButtonPosition(Page page, Block block, Block owner) {
        double[] icon = block.rect(), image = owner.rect();
        double width = icon[2] - icon[0], height = icon[3] - icon[1];
        double imageWidth = image[2] - image[0], imageHeight = image[3] - image[1];
        double sizeLimit = "pt".equals(page.coordinateUnit()) ? 12 : Math.min(page.width(), page.height()) * 0.02;
        // A lone cross can also be mathematical. Limit automatic handling to small controls in the image corner.
        return contains(image, icon, 0) && width <= Math.min(sizeLimit, 0.05 * imageWidth)
                && height <= Math.min(sizeLimit, 0.15 * imageHeight) && width >= 0.6 * height && height >= 0.6 * width
                && icon[0] + width / 2 >= image[0] + 0.70 * imageWidth
                && icon[1] + height / 2 <= image[1] + 0.30 * imageHeight
                && page.blocks().stream().noneMatch(other -> PROTECTED_TYPES.contains(String.valueOf(other.type()))
                && bounded(page, other) && overlaps(icon, other.rect()));
    }

    private static boolean overlaps(double[] first, double[] second) {
        return first[0] < second[2] && first[2] > second[0] && first[1] < second[3] && first[3] > second[1];
    }

    private static boolean approvedFigure(String markdown, Block block, boolean standaloneOnly) {
        boolean original = standaloneOnly && DocumentBlockReview.ORIGINAL.equals(block.quality());
        boolean imageOnly = standaloneOnly && IMAGE_ONLY_QUALITIES.contains(String.valueOf(block.quality()))
                && (block.cleanText() == null || block.cleanText().isBlank()) && (block.rawText() == null || block.rawText().isBlank());
        return validId(block.id()) && (original || imageOnly || FIGURE_QUALITIES.contains(String.valueOf(block.quality())))
                && block.src() != null && block.latex() == null && block.latexStatus() == null
                && (original || !DocumentBlockReview.hasLocalScanDecision(block)) && !hasQuestion(block)
                && exactRange(markdown, block) && IMAGE_TAG.matcher(block.markdown()).matches()
                && block.markdown().startsWith("<img src=\"" + block.src() + "\"");
    }

    private static boolean validId(String id) {
        return id != null && !id.isBlank() && id.length() <= 250 && id.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean hasQuestion(Block block) {
        return block.presentation() != null && block.presentation().questionText() != null
                && !block.presentation().questionText().isBlank();
    }

    private static boolean exactRange(String markdown, Block block) {
        int start = block.markdownStart(), end = block.markdownEnd();
        return start >= 0 && end > start && end <= markdown.length() && block.markdown() != null
                && block.markdown().length() == end - start && markdown.startsWith(block.markdown(), start);
    }

    private static Set<Range> visibleImageRanges(String markdown) {
        var ranges = new HashSet<Range>();
        MARKDOWN.parse(markdown).accept(new AbstractVisitor() {
            @Override public void visit(HtmlInline html) { add(html.getLiteral(), html.getSourceSpans()); }
            @Override public void visit(HtmlBlock html) { add(html.getLiteral(), html.getSourceSpans()); }
            private void add(String literal, List<SourceSpan> spans) {
                if (spans.size() != 1 || !IMAGE_TAG.matcher(literal.stripTrailing()).matches()) return;
                SourceSpan span = spans.getFirst();
                int start = span.getInputIndex();
                ranges.add(new Range(start, start + span.getLength()));
            }
        });
        return ranges;
    }

    private static Block uniqueOwner(Page page, Block fragment, List<Block> owners) {
        Block owner = null;
        for (var figure : owners) {
            if (!contains(figure.rect(), fragment.rect(), "pt".equals(page.coordinateUnit()) ? 0.25 : 1)) continue;
            if (owner != null) return null;
            owner = figure;
        }
        return owner;
    }

    private static boolean contains(double[] outer, double[] inner, double tolerance) {
        if (inner[0] < outer[0] - tolerance || inner[1] < outer[1] - tolerance
                || inner[2] > outer[2] + tolerance || inner[3] > outer[3] + tolerance) return false;
        double width = Math.min(outer[2], inner[2]) - Math.max(outer[0], inner[0]);
        double height = Math.min(outer[3], inner[3]) - Math.max(outer[1], inner[1]);
        return width > 0 && height > 0 && width / (inner[2] - inner[0]) * (height / (inner[3] - inner[1])) >= 0.995;
    }

    private static Extraction project(Extraction input, Map<Block, Resolution> decisions) {
        List<Block> displayed = input.pages().stream().flatMap(page -> page.blocks().stream())
                .filter(block -> block.markdownStart() >= 0)
                .sorted(Comparator.comparingInt(Block::markdownStart)).toList();
        var deletedBefore = new TreeMap<Integer, Integer>();
        var markdown = new StringBuilder(input.markdown().length());
        int start = 0, latestEnd = 0, deleted = 0;
        for (var block : displayed) {
            boolean remove = decisions.containsKey(block);
            if ((remove && block.markdownStart() < latestEnd) || block.markdownStart() < start)
                throw new IllegalStateException("装饰识别与原有 Markdown 定位冲突，请重新加载清洗报告");
            latestEnd = Math.max(latestEnd, block.markdownEnd());
            if (!remove) continue;
            markdown.append(input.markdown(), start, block.markdownStart());
            start = block.markdownEnd();
            deleted += start - block.markdownStart();
            deletedBefore.put(start, deleted);
        }
        markdown.append(input.markdown(), start, input.markdown().length());
        var pages = input.pages().stream().map(page -> new Page(page.page(), page.width(), page.height(),
                page.coordinateUnit(), page.method(), page.blocks().stream().map(block -> {
                    Resolution resolution = decisions.get(block);
                    int from = shift(block.markdownStart(), deletedBefore), to = shift(block.markdownEnd(), deletedBefore);
                    if (resolution == null && from == block.markdownStart() && to == block.markdownEnd()) return block;
                    return new Block(block.id(), block.type(), block.rawText(), block.cleanText(), block.page(), block.rect(),
                            block.width(), block.height(), block.confidence(), resolution == null ? block.quality() : resolution.quality(),
                            block.indexed(), block.start(), block.end(), block.level(), block.src(), block.latex(),
                            block.latexStatus(), resolution == null ? block.latexMessage() : resolution.message(),
                            resolution == null ? block.markdown() : "", resolution == null ? from : -1,
                            resolution == null ? to : -1, block.presentation());
                }).toList(), page.label())).toList();
        return new Extraction(input.status(), input.text(), input.chars(), input.error(), input.sourceSha256(),
                input.pipelineVersion(), pages, input.report(), markdown.toString(), input.format());
    }

    private static int shift(int offset, TreeMap<Integer, Integer> deletedBefore) {
        var entry = deletedBefore.floorEntry(offset);
        return entry == null ? offset : offset - entry.getValue();
    }

}
