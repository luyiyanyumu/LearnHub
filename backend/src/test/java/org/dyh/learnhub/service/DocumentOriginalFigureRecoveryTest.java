package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;
import static org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import static org.junit.jupiter.api.Assertions.*;

class DocumentOriginalFigureRecoveryTest {
    @TempDir Path directory;

    @Test void replacesOnlyMissingPreviewAndKeepsIndependentTextOffsets() throws Exception {
        Path pdf = source();
        var before = extraction(List.of(text("leading", "Synthetic text before the chart."),
                figure("lost", "", null, new double[]{12, 24, 80, 68}),
                text("trailing", "Synthetic text after the chart.")));

        var outcome = DocumentOriginalFigureRecovery.recover(10L, pdf, "pdf", before, Set.of());
        assertEquals(1, outcome.restored());
        var result = outcome.extraction();
        assertEquals(before.text(), result.text());
        assertSame(before.report(), result.report());
        var blocks = result.pages().getFirst().blocks();
        var original = before.pages().getFirst().blocks();
        var image = blocks.get(1);
        assertEquals("non_text", image.quality());
        assertFalse(image.indexed());
        assertEquals(-1, image.start());
        assertEquals(-1, image.end());
        assertArrayEquals(original.get(1).rect(), image.rect());
        assertTrue(image.markdown().startsWith("<img src=\"assets/"));
        assertArrayEquals(new DocumentMediaAssets(10L, pdf).existing(image.src()).png(),
                Files.readAllBytes(pdf.getParent().resolve(".derived/10").resolve(image.src())));
        assertEquals(before.markdown().substring(0, original.get(1).markdownStart()) + image.markdown()
                + before.markdown().substring(original.get(1).markdownEnd()), result.markdown());
        for (int i = 0; i < blocks.size(); i++) {
            var current = blocks.get(i);
            assertEquals(current.markdown(), result.markdown().substring(current.markdownStart(), current.markdownEnd()));
            assertEquals(original.get(i).start(), current.start());
            assertEquals(original.get(i).end(), current.end());
        }

        var retried = DocumentOriginalFigureRecovery.recover(10L, pdf, "pdf", result, Set.of(image.src()));
        assertEquals(0, retried.restored());
        assertSame(result, retried.extraction());
    }

    @Test void refusesVerifiedPicturesWholePagesDuplicatesAndFiguresWithText() throws Exception {
        Path pdf = source();
        String verified = "assets/" + "a".repeat(64) + ".png";
        var section = new double[]{12, 24, 80, 68};
        var before = extraction(List.of(text("leading", "Synthetic text anchor."),
                figure("already-present", "", verified, section),
                figure("p1-media", "", null, section),
                figure("whole", "", null, new double[]{0, 0, 120, 160}),
                figure("repeated", "", null, section),
                figure("repeated", "", null, section),
                figure("actual-value", "Synthetic label that still needs review.", null, section)));

        var outcome = DocumentOriginalFigureRecovery.recover(10L, pdf, "pdf", before, Set.of(verified));
        assertEquals(0, outcome.restored());
        assertSame(before, outcome.extraction());
        assertFalse(Files.exists(pdf.getParent().resolve(".derived")));
    }

    private Path source() throws Exception {
        Path path = directory.resolve("synthetic.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.addRect(30, 105, 20, 15);
                content.fill();
            }
            pdf.save(path.toFile());
        }
        return path;
    }

    private static Extraction extraction(List<Block> blocks) {
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, "a".repeat(64),
                DocumentIngestionService.STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", blocks)),
                new QualityReport(1, 1, 1, 0, null, List.of(), false, true)));
    }

    private static Block text(String id, String value) {
        return new Block(id, "para", value, value, 1, new double[]{4, 4, 100, 10}, 120, 160,
                0.95, "accepted", true, -1, -1);
    }

    private static Block figure(String id, String value, String src, double[] rect) {
        return new Block(id, "figure", value, value, 1, rect, 120, 160, null, "failed", false,
                -1, -1, 0, src, null, null, "图片提取失败", null, -1, -1);
    }
}
