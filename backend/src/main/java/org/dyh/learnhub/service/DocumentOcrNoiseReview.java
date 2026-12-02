package org.dyh.learnhub.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;

/** Crop saved OCR regions from the original PDF and accept only explicit, conservative exclusion evidence. */
final class DocumentOcrNoiseReview {
    private static final int MAX_SEED_LENGTH = 240;
    private static final int MAX_RESPONSE_LENGTH = 1_024;
    private static final int MAX_PANEL_WIDTH = 1_000;
    private static final int MAX_PANEL_HEIGHT = 490;
    private static final int PANEL_GAP = 12;
    private static final Duration MAX_REQUEST_TIME = Duration.ofSeconds(60);
    private static final Set<String> TEXT_TYPES = Set.of("para", "paragraph", "text");
    private static final Set<String> PROTECTED_TYPES = Set.of("formula", "equation", "code", "codeblock", "code_block",
            "table", "heading", "title", "caption", "list", "list_item", "bullet");
    private static final Set<String> NOISE_EVIDENCE = Set.of("blank_or_scan_artifact", "non_text_symbols");
    private static final Set<String> DECORATION_EVIDENCE = Set.of("watermark_or_background", "word_cloud_or_logo");
    private static final Set<String> KEEP_EVIDENCE = Set.of("readable_content", "unclear");
    private static final Pattern PROTECTED_MARKUP = Pattern.compile(
            "(?:`|\\$|\\\\(?:begin|end|frac|sqrt|\\[|\\()|!\\[|\\]\\(|<[/!?]?[A-Za-z]"
                    + "|(?:^|\\R)\\h*(?:#{1,6}\\h|\\|.*\\|\\h*(?:$|\\R)|[-+*]\\h|\\d+[.)]\\h))");
    private static final ObjectReader JSON = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    record Key(int page, String blockId) { }
    record Review(Set<Key> exclusions, int eligible, int checked) { }
    private record Candidate(Page page, Block block, String seed) { }
    private enum Decision { HOLD, EXCLUDE }

    private DocumentOcrNoiseReview() { }

    static Review review(Path source, Extraction input, DocumentDecorativeFigureClient client, Duration budget) {
        long started = System.nanoTime();
        List<Candidate> candidates = candidates(input);
        if (source == null || budget == null || budget.isZero() || budget.isNegative()
                || candidates.isEmpty() || client == null || !client.configured())
            return new Review(Set.of(), candidates.size(), 0);
        var exclusions = new LinkedHashSet<Key>();
        int checked = 0;
        int consecutiveFailures = 0;
        try (PDDocument pdf = Loader.loadPDF(source.toFile(), IOUtils.createTempFileOnlyStreamCache())) {
            for (var candidate : candidates) {
                long remaining = budget.toNanos() - (System.nanoTime() - started);
                if (remaining <= 0 || Thread.currentThread().isInterrupted()) break;
                Page page = candidate.page();
                if (!matchesPdfPage(pdf, page)) continue;
                byte[] evidence;
                try {
                    evidence = evidencePng(pdf, page, candidate.block().rect());
                } catch (IOException | RuntimeException unreadable) {
                    continue;
                }
                remaining = budget.toNanos() - (System.nanoTime() - started);
                if (remaining <= 0 || Thread.currentThread().isInterrupted()) break;
                String response = client.classifyOcrNoise(evidence, candidate.seed(),
                        Duration.ofNanos(Math.min(MAX_REQUEST_TIME.toNanos(), remaining)));
                if (Thread.currentThread().isInterrupted()) break;
                if (response == null) {
                    // An unavailable model should not consume the rest of a document's review time.
                    if (++consecutiveFailures >= 2) break;
                    continue;
                }
                consecutiveFailures = 0;
                Decision decision = decision(response);
                if (decision == null) continue;
                checked++;
                if (decision == Decision.EXCLUDE) exclusions.add(new Key(page.page(), candidate.block().id()));
            }
        } catch (IOException unavailable) {
            // A PDF that cannot be opened supplies no evidence. Earlier completed checks remain valid.
        }
        return new Review(Set.copyOf(exclusions), candidates.size(), checked);
    }

    private static List<Candidate> candidates(Extraction input) {
        var seenPages = new HashSet<Integer>();
        var duplicatePages = new HashSet<Integer>();
        for (var page : input.pages()) if (!seenPages.add(page.page())) duplicatePages.add(page.page());
        var candidates = new ArrayList<Candidate>();
        for (var page : input.pages()) {
            if (page.page() < 1 || duplicatePages.contains(page.page()) || !"pt".equals(page.coordinateUnit())
                    || !Double.isFinite(page.width()) || !Double.isFinite(page.height())
                    || page.width() <= 0 || page.height() <= 0 || !DocumentIngestionService.isCompletedPage(page)) continue;
            var seenIds = new HashSet<String>();
            var duplicateIds = new HashSet<String>();
            for (var block : page.blocks()) if (!seenIds.add(block.id())) duplicateIds.add(block.id());
            for (var block : page.blocks()) {
                if (duplicateIds.contains(block.id()) || !eligibleBlock(page, block)) continue;
                String seed = block.cleanText() == null || block.cleanText().isBlank() ? block.rawText() : block.cleanText();
                if (ordinaryShortFragment(seed) && ordinaryOrBlank(block.rawText()) && ordinaryOrBlank(block.markdown()))
                    candidates.add(new Candidate(page, block, seed.strip()));
            }
        }
        return candidates;
    }

    private static boolean eligibleBlock(Page page, Block block) {
        String id = block.id();
        if (id == null || id.isBlank() || id.length() > 250 || id.codePoints().anyMatch(Character::isISOControl)
                || !TEXT_TYPES.contains(String.valueOf(block.type())) || !"low_confidence".equals(block.quality())
                || block.indexed() || block.start() != -1 || block.end() != -1 || block.level() > 0
                || block.src() != null || block.latex() != null || block.latexStatus() != null
                || block.latexMessage() != null || block.presentation() != null
                || !DocumentDecorativeReview.standaloneRegion(page, block)) return false;
        return page.blocks().stream().noneMatch(other -> other != block && overlapsProtectedContent(block.rect(), other));
    }

    private static boolean overlapsProtectedContent(double[] target, Block block) {
        double[] other = block.rect();
        if (other == null || other.length != 4) return false;
        double width = Math.min(target[2], other[2]) - Math.max(target[0], other[0]);
        double height = Math.min(target[3], other[3]) - Math.max(target[1], other[1]);
        if (!(width > 0 && height > 0)) return false;
        String type = String.valueOf(block.type());
        if (PROTECTED_TYPES.contains(type) || type.matches("heading[1-6]")
                || block.latex() != null || block.latexStatus() != null) return true;
        if (!block.indexed() || DocumentBlockReview.isFigure(block)) return false;
        // OCR sometimes emits a cover-logo box that wraps a small, already retained line of text.
        boolean enclosedLine = TEXT_TYPES.contains(type)
                && other[0] >= target[0] && other[1] >= target[1] && other[2] <= target[2] && other[3] <= target[3]
                && width * height <= (target[2] - target[0]) * (target[3] - target[1]) / 5;
        return !enclosedLine;
    }

    private static boolean ordinaryOrBlank(String text) {
        return text == null || text.isBlank() || ordinaryShortFragment(text);
    }

    private static boolean ordinaryShortFragment(String text) {
        return text != null && !text.isBlank() && text.length() <= MAX_SEED_LENGTH
                && text.lines().limit(4).count() <= 3 && !PROTECTED_MARKUP.matcher(text).find()
                && DocumentCodeFromFormula.detect(text, text) == null;
    }

    private static boolean matchesPdfPage(PDDocument pdf, Page page) {
        if (page.page() > pdf.getNumberOfPages()) return false;
        var source = pdf.getPage(page.page() - 1);
        var box = source.getCropBox();
        boolean rotated = Math.floorMod(source.getRotation(), 180) != 0;
        return Math.abs(page.width() - (rotated ? box.getHeight() : box.getWidth())) < .05
                && Math.abs(page.height() - (rotated ? box.getWidth() : box.getHeight())) < .05;
    }

    private static byte[] evidencePng(PDDocument pdf, Page page, double[] target) throws IOException {
        double vertical = Math.min(120, Math.max(42, (target[3] - target[1]) * 1.5));
        double[] context = {Math.max(0, target[0] - 70), Math.max(0, target[1] - vertical),
                Math.min(page.width(), target[2] + 70), Math.min(page.height(), target[3] + vertical)};
        var exact = decode(DocumentMediaAssets.pdfPng(pdf, page.page(), target));
        try {
            var wider = decode(DocumentMediaAssets.pdfPng(pdf, page.page(), context));
            try {
                return composeEvidence(exact, wider, target, context);
            } finally {
                wider.flush();
            }
        } finally {
            exact.flush();
        }
    }

    private static BufferedImage decode(byte[] png) throws IOException {
        var image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null) throw new IOException("原文裁图不可读");
        return image;
    }

    private record Size(int width, int height) { }

    private static Size panelSize(BufferedImage image) {
        double scale = Math.min(1, Math.min((double) MAX_PANEL_WIDTH / image.getWidth(),
                (double) MAX_PANEL_HEIGHT / image.getHeight()));
        return new Size(Math.max(1, (int) Math.round(image.getWidth() * scale)),
                Math.max(1, (int) Math.round(image.getHeight() * scale)));
    }

    private static byte[] composeEvidence(BufferedImage exact, BufferedImage wider,
                                          double[] target, double[] context) throws IOException {
        var upper = panelSize(exact);
        var lower = panelSize(wider);
        int width = Math.max(upper.width(), lower.width());
        int contextY = upper.height() + PANEL_GAP;
        int lowerX = (width - lower.width()) / 2;
        var composite = new BufferedImage(width, contextY + lower.height(), BufferedImage.TYPE_INT_RGB);
        try {
            Graphics2D graphics = composite.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                graphics.setColor(new Color(225, 225, 225));
                graphics.fillRect(0, 0, composite.getWidth(), composite.getHeight());
                graphics.drawImage(exact, (width - upper.width()) / 2, 0, upper.width(), upper.height(), null);
                graphics.drawImage(wider, lowerX, contextY, lower.width(), lower.height(), null);
                graphics.clipRect(lowerX, contextY, lower.width(), lower.height());
                double scaleX = lower.width() / (context[2] - context[0]);
                double scaleY = lower.height() / (context[3] - context[1]);
                int left = lowerX + (int) Math.floor((target[0] - context[0]) * scaleX);
                int top = contextY + (int) Math.floor((target[1] - context[1]) * scaleY);
                int right = lowerX + (int) Math.ceil((target[2] - context[0]) * scaleX);
                int bottom = contextY + (int) Math.ceil((target[3] - context[1]) * scaleY);
                graphics.setColor(Color.RED);
                graphics.setStroke(new BasicStroke(2f));
                graphics.drawRect(left - 1, top - 1, right - left + 1, bottom - top + 1);
            } finally {
                graphics.dispose();
            }
            var png = new ByteArrayOutputStream();
            if (!ImageIO.write(composite, "png", png)) throw new IOException("无法编码原文裁图");
            return png.toByteArray();
        } finally {
            composite.flush();
        }
    }

    static boolean shouldExclude(String response) {
        return decision(response) == Decision.EXCLUDE;
    }

    private static Decision decision(String response) {
        if (response == null || response.isBlank() || response.length() > MAX_RESPONSE_LENGTH) return null;
        try {
            JsonNode result = JSON.readTree(response);
            if (result == null || !result.isObject() || result.size() != 4) return null;
            String action = result.path("decision").asText("");
            String confidence = result.path("certainty").asText("");
            String evidence = result.path("evidence").asText("");
            var content = result.path("hasMeaningfulContent");
            if (!"high".equals(confidence) && !"low".equals(confidence) || !content.isBoolean()
                    || !NOISE_EVIDENCE.contains(evidence) && !DECORATION_EVIDENCE.contains(evidence)
                    && !KEEP_EVIDENCE.contains(evidence)) return null;
            boolean validEvidence = switch (action) {
                case "exclude_noise" -> NOISE_EVIDENCE.contains(evidence);
                case "exclude_decoration" -> DECORATION_EVIDENCE.contains(evidence);
                case "keep" -> false;
                default -> { yield false; }
            };
            if (!"keep".equals(action) && !"exclude_noise".equals(action) && !"exclude_decoration".equals(action)) return null;
            return validEvidence && "high".equals(confidence) && !content.booleanValue() ? Decision.EXCLUDE : Decision.HOLD;
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }
}
