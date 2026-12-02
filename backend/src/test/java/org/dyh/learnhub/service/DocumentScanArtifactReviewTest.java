package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;
import static org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentScanArtifactReviewTest {
    @TempDir Path directory;

    @Test void verifiesOnlyTheExactStripeAndKeepsSingleLetterHeadingsWhereThereIsInk() throws IOException {
        Path pdf = source();
        var report = report(120, "ocr",
                heading("blank-stripe", "Y", "Y", new double[]{4, 31, 116, 32}),
                heading("visible-ink", "A", "A", new double[]{4, 52, 116, 53}));

        var detected = DocumentScanArtifactReview.detect(pdf, "pdf", report);

        assertEquals(1, detected.size());
        assertSame(report.pages().getFirst().blocks().get(1), detected.iterator().next());
    }

    @Test void holdsTextFromStaleGeometryDigitalTextOrAmbiguousRecognition() throws IOException {
        Path pdf = source();
        var stripe = heading("stripe", "Y", "Y", new double[]{4, 31, 116, 32});
        assertTrue(DocumentScanArtifactReview.detect(pdf, "pdf", report(119, "ocr", stripe)).isEmpty());
        assertTrue(DocumentScanArtifactReview.detect(pdf, "pdf", report(120, "pdf_text", stripe)).isEmpty());
        assertTrue(DocumentScanArtifactReview.detect(directory.resolve("missing.pdf"), "pdf",
                report(120, "ocr", stripe)).isEmpty());

        var report = report(120, "ocr",
                heading("narrow", "Y", "Y", new double[]{4, 70, 60, 71}),
                heading("tall", "Y", "Y", new double[]{4, 75, 116, 79}),
                heading("different-source", "Y", "Z", new double[]{4, 90, 116, 91}),
                heading("meaningful-word", "Heading", "Heading", new double[]{4, 100, 116, 101}),
                stripe, new Block("overlap", "formula", "", "", 1, new double[]{20, 31, 28, 33},
                        120, 160, .9, "non_text", false, -1, -1));
        assertTrue(DocumentScanArtifactReview.detect(pdf, "pdf", report).isEmpty());
    }

    private Path source() throws IOException {
        Path path = directory.resolve("synthetic-scan.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.setNonStrokingColor(Color.WHITE);
                content.addRect(0, 0, 120, 160);
                content.fill();
                content.setNonStrokingColor(Color.BLACK);
                content.addRect(16, 130, 60, 6);
                content.addRect(38, 106, 24, 3);
                content.fill();
            }
            pdf.save(path.toFile());
        }
        return path;
    }

    private static Extraction report(double width, String method, Block... candidates) {
        var blocks = new java.util.ArrayList<Block>();
        blocks.add(new Block("accepted", "para", "正文", "正文", 1, new double[]{4, 4, 80, 10},
                width, 160, .96, "accepted", true, -1, -1));
        blocks.addAll(List.of(candidates));
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, "a".repeat(64),
                DocumentIngestionService.STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, width, 160, "pt", method, List.copyOf(blocks))),
                new QualityReport(1, 1, 1, 0, null, List.of(), false, true)));
    }

    private static Block heading(String id, String raw, String clean, double[] rect) {
        return new Block(id, "heading", raw, clean, 1, rect, 120, 160, .30, "low_confidence", false, -1, -1);
    }
}
