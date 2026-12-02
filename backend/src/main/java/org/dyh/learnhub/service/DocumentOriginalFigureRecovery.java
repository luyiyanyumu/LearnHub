package org.dyh.learnhub.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;

/** Restores a saved figure preview from its physical source rectangle, without re-running recognition. */
final class DocumentOriginalFigureRecovery {
    private static final Set<String> RASTER_FORMATS = Set.of("png", "jpg", "jpeg", "jfif", "tif", "tiff", "bmp", "gif", "webp");
    private static final Set<String> FAILED_QUALITIES = Set.of("failed", "pending", "non_text", "empty", "vision_uncertain", "vision_unavailable");
    private static final Set<String> PLACEHOLDERS = Set.of("[原图未能提取，请查看原件]", "[图片未能提取，请查看原文]");
    private static final Pattern ASSET_PATH = Pattern.compile("assets/[a-f0-9]{64}\\.png");
    private static final Pattern IMAGE_MARKUP = Pattern.compile(
            "<img src=\"(assets/[a-f0-9]{64}\\.png)\"(?: width=\"[1-9][0-9]*\")?(?: height=\"[1-9][0-9]*\")? alt=\"原图\">");

    private DocumentOriginalFigureRecovery() { }

    record Result(Extraction extraction, int restored) { }
    private record Figure(Page page, Block block) { }
    private record Replacement(Block block, String markup) { }

    static Result recover(Long id, Path source, String ext, Extraction input, Set<String> verifiedAssets) {
        var unchanged = new Result(input, 0);
        String format = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        boolean pdfSource = "pdf".equals(format);
        if (input.markdown() == null || input.markdown().isBlank() || !pdfSource && !RASTER_FORMATS.contains(format))
            return unchanged;
        var figures = candidates(input, pdfSource, verifiedAssets);
        if (figures.isEmpty() || !nonOverlappingMarkdown(input)) return unchanged;

        var replacements = new IdentityHashMap<Block, Replacement>();
        try (PDDocument pdf = pdfSource ? Loader.loadPDF(source.toFile()) : null) {
            var assets = new DocumentMediaAssets(id, source);
            for (Figure figure : figures) {
                if (Thread.currentThread().isInterrupted()) return unchanged;
                var page = figure.page();
                var block = figure.block();
                if (pdf != null && !matchesPdfPage(pdf, page)) continue;
                try {
                    var asset = pdf == null ? assets.raster(source, page.page() - 1, block.rect())
                            : assets.pdf(pdf, page.page(), block.rect());
                    var recovered = recoveredFigure(block, asset.src());
                    replacements.put(block, new Replacement(recovered, DocumentMarkdownWriter.image(recovered, page)));
                } catch (Exception unavailable) {
                    // A single unreadable crop leaves its original review block and source location intact.
                }
            }
        } catch (IOException unavailable) {
            return unchanged;
        }
        return replacements.isEmpty() ? unchanged
                : new Result(replacePreviews(input, figures, replacements), replacements.size());
    }

    private static List<Figure> candidates(Extraction input, boolean pdf, Set<String> verifiedAssets) {
        var uniquePages = new HashSet<Integer>();
        var duplicatePages = new HashSet<Integer>();
        for (Page page : input.pages()) if (!uniquePages.add(page.page())) duplicatePages.add(page.page());
        var figures = new ArrayList<Figure>();
        for (Page page : input.pages()) {
            if (duplicatePages.contains(page.page()) || page.page() < 1 || page.page() > input.report().totalPages()
                    || !(pdf ? "pt" : "px").equals(page.coordinateUnit())
                    || !Double.isFinite(page.width()) || !Double.isFinite(page.height())
                    || page.width() <= 0 || page.height() <= 0) continue;
            var uniqueIds = new HashSet<String>();
            var duplicateIds = new HashSet<String>();
            for (Block block : page.blocks()) if (!uniqueIds.add(block.id())) duplicateIds.add(block.id());
            for (Block block : page.blocks()) {
                if (!duplicateIds.contains(block.id()) && eligible(input.markdown(), page, block, verifiedAssets))
                    figures.add(new Figure(page, block));
            }
        }
        figures.sort(Comparator.comparingInt(figure -> figure.block().markdownStart()));
        return figures;
    }

    private static boolean eligible(String markdown, Page page, Block block, Set<String> verifiedAssets) {
        if (!DocumentBlockReview.isFigure(block) || block.indexed() || !FAILED_QUALITIES.contains(String.valueOf(block.quality()))
                || DocumentBlockReview.hasLocalScanDecision(block) || StringUtils.hasText(block.rawText())
                || StringUtils.hasText(block.cleanText()) || StringUtils.hasText(block.latex()) || StringUtils.hasText(block.latexStatus())
                || block.start() != -1 || block.end() != -1 || !StringUtils.hasText(block.id())
                || block.id().equals("p" + page.page() + "-media")) return false;
        var display = block.presentation();
        if (display != null && (StringUtils.hasText(display.questionText())
                || StringUtils.hasText(display.placement()) && !"block".equals(display.placement()))) return false;
        if (verified(block.src(), verifiedAssets) || !standaloneRect(page, block)) return false;
        int start = block.markdownStart(), end = block.markdownEnd();
        String previous = block.markdown();
        if (start < 0 || end <= start || end > markdown.length() || previous == null || previous.length() != end - start
                || !markdown.startsWith(previous, start) || start > 0 && markdown.charAt(start - 1) != '\n'
                || end < markdown.length() && markdown.charAt(end) != '\n') return false;
        if (PLACEHOLDERS.contains(previous)) return true;
        var missingImage = IMAGE_MARKUP.matcher(previous);
        return missingImage.matches() && missingImage.group(1).equals(block.src());
    }

    private static boolean verified(String src, Set<String> verifiedAssets) {
        return src != null && ASSET_PATH.matcher(src).matches()
                && (verifiedAssets.contains(src) || verifiedAssets.contains(src.substring(7, 71)));
    }

    private static boolean standaloneRect(Page page, Block block) {
        double[] area = block.rect();
        return block.page() == page.page() && area != null && area.length == 4 && Arrays.stream(area).allMatch(Double::isFinite)
                && area[0] >= 0 && area[1] >= 0 && area[2] <= page.width() && area[3] <= page.height()
                && area[2] > area[0] && area[3] > area[1]
                && !(area[0] <= 0.5 && area[1] <= 0.5 && page.width() - area[2] <= 0.5 && page.height() - area[3] <= 0.5);
    }

    private static boolean matchesPdfPage(PDDocument pdf, Page page) {
        if (page.page() > pdf.getNumberOfPages()) return false;
        var original = pdf.getPage(page.page() - 1);
        var crop = original.getCropBox();
        boolean rotated = Math.floorMod(original.getRotation(), 180) != 0;
        return Math.abs(page.width() - (rotated ? crop.getHeight() : crop.getWidth())) < .01
                && Math.abs(page.height() - (rotated ? crop.getWidth() : crop.getHeight())) < .01;
    }

    private static boolean nonOverlappingMarkdown(Extraction input) {
        var ordered = input.pages().stream().flatMap(page -> page.blocks().stream()).filter(block -> block.markdownStart() >= 0)
                .sorted(Comparator.comparingInt(Block::markdownStart)).toList();
        int end = 0;
        for (Block block : ordered) {
            if (block.markdownStart() < end || block.markdownEnd() <= block.markdownStart()
                    || block.markdownEnd() > input.markdown().length()) return false;
            end = block.markdownEnd();
        }
        return true;
    }

    private static Block recoveredFigure(Block original, String src) {
        return new Block(original.id(), original.type(), original.rawText(), original.cleanText(), original.page(), original.rect(),
                original.width(), original.height(), original.confidence(), "non_text", false, original.start(), original.end(),
                original.level(), src, original.latex(), original.latexStatus(), "已恢复原图", null, -1, -1, original.presentation());
    }

    private static Extraction replacePreviews(Extraction input, List<Figure> figures, Map<Block, Replacement> replacements) {
        // Only the image placeholders move. Retrieval text, block offsets into that text and report coverage stay pinned.
        var markup = new StringBuilder(input.markdown().length());
        var shifts = new TreeMap<Integer, Integer>();
        int copied = 0;
        for (Figure figure : figures) {
            var original = figure.block();
            var replacement = replacements.get(original);
            if (replacement == null) continue;
            markup.append(input.markdown(), copied, original.markdownStart()).append(replacement.markup());
            copied = original.markdownEnd();
            shifts.put(copied, markup.length() - copied);
        }
        markup.append(input.markdown(), copied, input.markdown().length());
        var pages = input.pages().stream().map(page -> new Page(page.page(), page.width(), page.height(),
                page.coordinateUnit(), page.method(), page.blocks().stream()
                .map(block -> updatePreview(block, replacements.get(block), shifts)).toList(), page.label())).toList();
        return new Extraction(input.status(), input.text(), input.chars(), input.error(), input.sourceSha256(),
                input.pipelineVersion(), pages, input.report(), markup.toString(), input.format());
    }

    private static Block updatePreview(Block original, Replacement replacement, TreeMap<Integer, Integer> shifts) {
        int start = shifted(original.markdownStart(), shifts), end = shifted(original.markdownEnd(), shifts);
        if (replacement == null && start == original.markdownStart() && end == original.markdownEnd()) return original;
        var source = replacement == null ? original : replacement.block();
        String markup = replacement == null ? original.markdown() : replacement.markup();
        return new Block(source.id(), source.type(), source.rawText(), source.cleanText(), source.page(), source.rect(),
                source.width(), source.height(), source.confidence(), source.quality(), source.indexed(), source.start(), source.end(),
                source.level(), source.src(), source.latex(), source.latexStatus(), source.latexMessage(), markup, start, end, source.presentation());
    }

    private static int shifted(int offset, TreeMap<Integer, Integer> shifts) {
        var adjustment = shifts.floorEntry(offset);
        return adjustment == null ? offset : offset + adjustment.getValue();
    }
}
