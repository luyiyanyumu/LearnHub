package org.dyh.learnhub.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;

/** Verify empty physical OCR stripes before treating their hallucinated headings as scan artifacts. */
final class DocumentScanArtifactReview {
    private static final double MAX_CONFIDENCE = 0.35;
    private static final double MAX_HEIGHT_PT = 2;
    private static final double MIN_PAGE_WIDTH_RATIO = 0.8;
    private static final int MIN_PIXEL_BRIGHTNESS = 225;
    private static final int MIN_MEAN_BRIGHTNESS = 250;
    private static final Pattern LETTER_HEADING = Pattern.compile("#{1,6} (\\p{L})");

    private DocumentScanArtifactReview() { }

    private record Stripe(Page page, Block block) { }

    static Set<Block> detect(Path source, String ext, Extraction input) {
        if (!"pdf".equalsIgnoreCase(ext) || source == null || input == null
                || input.markdown() == null || input.markdown().isEmpty()) return Set.of();
        var stripes = candidates(input);
        if (stripes.isEmpty()) return Set.of();

        Set<Block> matches = Collections.newSetFromMap(new IdentityHashMap<>());
        try (PDDocument pdf = Loader.loadPDF(source.toFile())) {
            for (var stripe : stripes) {
                if (Thread.currentThread().isInterrupted()) return Set.of();
                if (!matchesPdfPage(pdf, stripe.page())) continue;
                try {
                    var png = DocumentMediaAssets.pdfPng(pdf, stripe.page().page(), stripe.block().rect());
                    if (isNearlyWhite(png)) matches.add(stripe.block());
                } catch (IOException | RuntimeException unreadable) {
                    // A missing or unreadable crop supplies no evidence for resolving this block.
                }
            }
        } catch (IOException unavailable) {
            return Set.of();
        }
        return Collections.unmodifiableSet(matches);
    }

    private static List<Stripe> candidates(Extraction input) {
        var seenPages = new HashSet<Integer>();
        var duplicatePages = new HashSet<Integer>();
        for (Page page : input.pages()) if (!seenPages.add(page.page())) duplicatePages.add(page.page());
        var candidates = new ArrayList<Stripe>();
        for (Page page : input.pages()) {
            if (duplicatePages.contains(page.page()) || page.page() < 1 || !"ocr".equals(page.method())
                    || !"pt".equals(page.coordinateUnit()) || !DocumentIngestionService.isCompletedPage(page)
                    || !Double.isFinite(page.width()) || !Double.isFinite(page.height())
                    || page.width() <= 0 || page.height() <= 0) continue;
            var seenIds = new HashSet<String>();
            var duplicateIds = new HashSet<String>();
            for (Block block : page.blocks()) if (!seenIds.add(block.id())) duplicateIds.add(block.id());
            for (Block block : page.blocks()) {
                if (!duplicateIds.contains(block.id()) && eligible(input.markdown(), page, block))
                    candidates.add(new Stripe(page, block));
            }
        }
        return candidates;
    }

    private static boolean eligible(String markdown, Page page, Block block) {
        if (!"heading".equals(block.type()) || !"low_confidence".equals(block.quality()) || block.indexed()
                || block.start() != -1 || block.end() != -1 || block.src() != null || block.latex() != null
                || block.latexStatus() != null || block.latexMessage() != null || block.presentation() != null
                || block.page() != page.page() || block.id() == null || block.id().isBlank()
                || block.confidence() == null || !Double.isFinite(block.confidence())
                || block.confidence() < 0 || block.confidence() > MAX_CONFIDENCE) return false;

        double[] rect = block.rect();
        if (!bounded(rect, page) || rect[2] - rect[0] < MIN_PAGE_WIDTH_RATIO * page.width()
                || rect[3] - rect[1] > MAX_HEIGHT_PT || !singleLetterHeading(markdown, block)) return false;
        return page.blocks().stream().noneMatch(other ->
                other != block && bounded(other.rect(), page) && overlaps(rect, other.rect()));
    }

    private static boolean singleLetterHeading(String markdown, Block block) {
        int start = block.markdownStart(), end = block.markdownEnd();
        String display = block.markdown();
        if (start < 0 || end <= start || end > markdown.length() || display == null || display.length() != end - start
                || !markdown.startsWith(display, start) || start > 0 && markdown.charAt(start - 1) != '\n'
                || end < markdown.length() && markdown.charAt(end) != '\n'
                || block.rawText() == null || block.cleanText() == null) return false;
        var heading = LETTER_HEADING.matcher(display);
        return heading.matches() && heading.group(1).equals(block.rawText().strip())
                && heading.group(1).equals(block.cleanText().strip());
    }

    private static boolean bounded(double[] rect, Page page) {
        return rect != null && rect.length == 4 && Double.isFinite(rect[0]) && Double.isFinite(rect[1])
                && Double.isFinite(rect[2]) && Double.isFinite(rect[3]) && rect[0] >= 0 && rect[1] >= 0
                && rect[2] <= page.width() && rect[3] <= page.height() && rect[2] > rect[0] && rect[3] > rect[1];
    }

    private static boolean overlaps(double[] stripe, double[] other) {
        return stripe[0] < other[2] && stripe[2] > other[0] && stripe[1] < other[3] && stripe[3] > other[1];
    }

    private static boolean matchesPdfPage(PDDocument pdf, Page page) {
        if (page.page() > pdf.getNumberOfPages()) return false;
        var source = pdf.getPage(page.page() - 1);
        var box = source.getCropBox();
        boolean rotated = Math.floorMod(source.getRotation(), 180) != 0;
        return Math.abs(page.width() - (rotated ? box.getHeight() : box.getWidth())) < .01
                && Math.abs(page.height() - (rotated ? box.getWidth() : box.getHeight())) < .01;
    }

    private static boolean isNearlyWhite(byte[] png) throws IOException {
        var image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null) return false;
        try {
            long brightness = 0;
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                int rgb = image.getRGB(x, y);
                int channel = Math.min((rgb >>> 16) & 0xff, Math.min((rgb >>> 8) & 0xff, rgb & 0xff));
                if (channel < MIN_PIXEL_BRIGHTNESS) return false;
                brightness += channel;
            }
            return brightness >= (long) MIN_MEAN_BRIGHTNESS * image.getWidth() * image.getHeight();
        } finally {
            image.flush();
        }
    }
}
