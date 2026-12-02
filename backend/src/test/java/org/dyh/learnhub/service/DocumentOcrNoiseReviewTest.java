package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;
import static org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentOcrNoiseReviewTest {
    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final String NOISE = response("exclude_noise", "high", false, "blank_or_scan_artifact");
    private static final String DECORATION = response("exclude_decoration", "high", false, "word_cloud_or_logo");
    private static final String UNSURE = response("keep", "low", true, "unclear");

    @TempDir Path directory;

    @Test void acceptsOnlyHighCertaintyExclusionsWithMatchingEvidence() {
        assertTrue(DocumentOcrNoiseReview.shouldExclude(NOISE));
        assertTrue(DocumentOcrNoiseReview.shouldExclude(DECORATION));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(UNSURE));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(response("exclude_noise", "low", false, "blank_or_scan_artifact")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(response("exclude_noise", "high", true, "blank_or_scan_artifact")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(response("exclude_noise", "high", false, "watermark_or_background")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(response("exclude_decoration", "high", false, "non_text_symbols")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(response("exclude", "high", false, "blank_or_scan_artifact")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(NOISE.replace("false", "\"false\"")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(NOISE.replace("\"high\"", "\"low\",\"certainty\":\"high\"")));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(NOISE + " {}"));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(NOISE.substring(0, NOISE.length() - 1) + ",\"note\":\"\"}"));
        assertFalse(DocumentOcrNoiseReview.shouldExclude(null));
    }

    @Test void usesPhysicalCropAndContextForOnlyEligibleText() throws IOException {
        var model = mock(DocumentDecorativeFigureClient.class);
        when(model.configured()).thenReturn(true);
        var seen = new ArrayList<String>();
        when(model.classifyOcrNoise(any(), anyString(), any())).thenAnswer(invocation -> {
            byte[] png = invocation.getArgument(0);
            String seed = invocation.getArgument(1);
            seen.add(seed);
            Duration requestTime = invocation.getArgument(2);
            assertFalse(requestTime.isNegative());
            assertTrue(requestTime.compareTo(BUDGET) <= 0);
            var image = ImageIO.read(new ByteArrayInputStream(png));
            assertNotNull(image);
            assertTrue(image.getWidth() <= 1024 && image.getHeight() <= 1024);
            boolean lowerRed = false;
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++)
                if (image.getRGB(x, y) == Color.RED.getRGB()) lowerRed = true;
            assertTrue(lowerRed, "the padded context must outline the exact source region");
            image.flush();
            return seen.size() == 1 ? DECORATION : UNSURE;
        });
        var result = DocumentOcrNoiseReview.review(source(), extraction(
                completed(pageBlock("ornament", "para", "Zrt49 | 模拟学院", new double[]{20, 20, 85, 32}),
                        pageBlock("unclear", "paragraph", "?", new double[]{30, 55, 47, 65}),
                        pageBlock("long", "para", "整段正文".repeat(80), new double[]{24, 70, 180, 85}),
                        pageBlock("formula", "formula", "", new double[]{4, 5, 17, 16}),
                        pageBlock("overlaps-formula", "para", "J", new double[]{3, 9, 20, 17}),
                        pageBlock("heading", "heading", "章节标题", new double[]{90, 18, 190, 34}),
                        pageBlock("code", "para", "`SELECT 1`", new double[]{70, 42, 100, 52}),
                        pageBlock("outside", "para", "z", new double[]{20, 25, 205, 45}),
                        pageBlock("duplicate", "para", "?", new double[]{8, 90, 20, 100}),
                        pageBlock("duplicate", "para", "v", new double[]{30, 90, 50, 100}))),
                model, BUDGET);

        assertEquals(List.of("Zrt49 | 模拟学院", "?"), seen);
        assertEquals(2, result.eligible());
        assertEquals(2, result.checked());
        assertEquals(Set.of(new DocumentOcrNoiseReview.Key(1, "ornament")), result.exclusions());
    }

    @Test void leavesUncertainCoordinatesAndUnavailableOrMalformedResultsUnchanged() throws IOException {
        Path source = source();
        var crop = pageBlock("artifact", "para", "Alq", new double[]{15, 35, 60, 41});
        var complete = completed(crop);
        var model = mock(DocumentDecorativeFigureClient.class);
        when(model.configured()).thenReturn(true);
        var stale = new Page(1, 199, complete.height(), "pt", complete.method(), complete.blocks());
        var incomplete = new Page(1, complete.width(), complete.height(), "pt", complete.method(), List.of(crop));
        assertEquals(0, DocumentOcrNoiseReview.review(source, extraction(stale), model, BUDGET).checked());
        assertEquals(0, DocumentOcrNoiseReview.review(source, extraction(incomplete), model, BUDGET).eligible());
        assertEquals(0, DocumentOcrNoiseReview.review(source, extraction(complete, complete), model, BUDGET).eligible());
        verify(model, never()).classifyOcrNoise(any(), anyString(), any());

        when(model.classifyOcrNoise(any(), anyString(), any())).thenReturn(NOISE + "\nToo much text");
        var malformed = DocumentOcrNoiseReview.review(source, extraction(complete), model, BUDGET);
        assertEquals(1, malformed.eligible());
        assertEquals(0, malformed.checked());
        assertTrue(malformed.exclusions().isEmpty());

        var offline = mock(DocumentDecorativeFigureClient.class);
        var unavailable = DocumentOcrNoiseReview.review(source, extraction(complete), offline, BUDGET);
        assertEquals(1, unavailable.eligible());
        assertEquals(0, unavailable.checked());
        assertTrue(unavailable.exclusions().isEmpty());
        verify(offline, never()).classifyOcrNoise(any(), anyString(), any());
    }

    private Path source() throws IOException {
        Path source = directory.resolve("synthetic.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(200, 220));
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.setNonStrokingColor(Color.BLACK);
                content.addRect(25, 193, 31, 3);
                content.fill();
            }
            pdf.save(source.toFile());
        }
        return source;
    }

    private static Page completed(Block... candidates) {
        var blocks = new ArrayList<Block>();
        blocks.add(new Block("body", "para", "正文已经通过", "正文已经通过", 1, new double[]{18, 150, 192, 200},
                200, 220, .97, "accepted", true, 0, 6));
        blocks.addAll(List.of(candidates));
        return new Page(1, 200, 220, "pt", "ocr", List.copyOf(blocks));
    }

    private static Extraction extraction(Page... pages) {
        return new Extraction("ok", "正文已经通过", 6, null, "a".repeat(64),
                DocumentIngestionService.STRUCTURED_PIPELINE_VERSION, List.of(pages),
                new QualityReport(1, 1, 1, 0, null, List.of(), false, true));
    }

    private static Block pageBlock(String id, String type, String words, double[] rect) {
        return new Block(id, type, words, words, 1, rect, 200, 220, .25, "low_confidence", false, -1, -1);
    }

    private static String response(String decision, String certainty, boolean meaningful, String evidence) {
        return """
                {"decision":"%s","certainty":"%s","hasMeaningfulContent":%s,"evidence":"%s"}
                """.formatted(decision, certainty, meaningful, evidence).strip();
    }
}
