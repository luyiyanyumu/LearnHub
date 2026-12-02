package org.dyh.learnhub.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDPageLabelRange;
import org.apache.pdfbox.pdmodel.common.PDPageLabels;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentDeepSeekOcrHalfPageTest {
    private static final String REGION = "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,800]]<｜/box｜>\n";

    @TempDir Path temp;

    @Test void resumesOnlyTruncatedPagesAsOneBatchAndKeepsCompletedPages() throws Exception {
        var original = pdf();
        var previous = previous(original);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            Path upload = call.getArgument(0);
            assertNotEquals(original, upload);
            try (var halves = Loader.loadPDF(upload.toFile())) { assertEquals(4, halves.getNumberOfPages()); }
            return slices("Page two top", "Page two bottom", "Page three top", "Page three bottom");
        });

        var progress = new ArrayList<DocumentIngestionService.Progress>();
        var vision = availableVision();
        var ingestion = ingestion(cloud, vision);
        try {
            var result = ingestion.extractWithDeepSeekOcr(original, "pdf", previous, progress::add);
            assertEquals(3, result.completedPages());
            assertFalse(result.report().partial());
            assertEquals("Synthetic accepted first page\n\nPage two top\n\nPage two bottom\n\nPage three top\n\nPage three bottom", result.text());
            assertEquals(previous.sourceSha256(), result.sourceSha256());
            assertEquals(List.of("Sec-11", "Sec-12", "Sec-13"), result.pages().stream().map(DocumentIngestionService.Page::label).toList());
            assertEquals(List.of(2, 3), progress.stream().filter(p -> p.stage().equals("repairing"))
                    .map(DocumentIngestionService.Progress::currentPage).distinct().toList());
            assertTrue(result.report().warnings().isEmpty());
            verify(cloud).recognize(any(), eq("pdf"), any());
            verify(vision, never()).recognizePage(any(), any());
        } finally { ingestion.close(); }
    }

    @Test void splitsOnSizeRefusalAndKeepsEarlierRepairsWhenTheNextRequestIsAmbiguous() throws Exception {
        var original = pdf();
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var batchSizes = new ArrayList<Integer>();
        var uploads = new ArrayList<Path>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            Path upload = call.getArgument(0);
            uploads.add(upload);
            try (var halves = Loader.loadPDF(upload.toFile())) { batchSizes.add(halves.getNumberOfPages()); }
            return switch (batchSizes.size()) {
                case 1 -> throw new DocumentDeepSeekOcrClient.FileTooLarge();
                case 2 -> slices("Recovered page two top", "Recovered page two bottom");
                default -> throw new IllegalStateException("Synthetic provider timeout");
            };
        });

        var ingestion = ingestion(cloud);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original), null));
            assertEquals(List.of(4, 2, 2), batchSizes);
            assertTrue(uploads.stream().noneMatch(Files::exists));
            assertTrue(result.report().partial());
            assertEquals(2, result.completedPages());
            assertEquals(1, result.report().rejectedPages());
            assertTrue(result.text().contains("Recovered page two bottom"));
            assertTrue(result.markdown().contains("Original cutoff preview three"));
            assertFalse(result.text().contains("Original cutoff preview three"));
            verify(cloud, times(3)).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    @Test void rejectsAResponseWithMissingSlicesWithoutAssigningResultsToTheWrongPage() throws Exception {
        var original = pdf();
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(any(), eq("pdf"), any())).thenReturn(slices("Misaligned next page top", "Misaligned next page bottom"));

        var ingestion = ingestion(cloud);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original), null));
            assertTrue(result.report().partial());
            assertEquals(1, result.completedPages());
            assertEquals(2, result.report().rejectedPages());
            assertTrue(result.markdown().contains("Original cutoff preview two"));
            assertTrue(result.markdown().contains("Original cutoff preview three"));
            assertFalse(result.markdown().contains("Misaligned next page"));
            assertEquals(2, result.report().warnings().stream().filter(warning -> warning.contains("上下半页补扫返回的页序或数量")).count());
            verify(cloud).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    @Test void subdividesOnlyTheTruncatedTileAndRestoresOriginalPageCoordinates() throws Exception {
        double pageHeight = 405;
        var original = pdf(pageHeight, true);
        var previous = previous(original, pageHeight);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var uploads = new ArrayList<List<Double>>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            uploads.add(tileHeights(call.getArgument(0)));
            return switch (uploads.size()) {
                case 1 -> slicesWithTruncation(0, "Rejected first half", "Keep original bottom", "Page three top", "Page three bottom");
                case 2 -> slicesWithTruncation(1, "Retain upper quarter", "Rejected lower quarter");
                case 3 -> slices("Recover lower quarter first", "Recover lower quarter second");
                default -> throw new AssertionError("Only tiles with a confirmed length result should be split");
            };
        });

        var ingestion = ingestion(cloud);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous, null));
            assertEquals(List.of(4, 2, 2), uploads.stream().map(List::size).toList());
            assertEquals(3, result.completedPages());
            assertFalse(result.report().partial());
            assertTrue(result.report().warnings().isEmpty());
            var firstHalf = uploads.getFirst();
            var quarters = uploads.get(1);
            var eighths = uploads.getLast();
            assertEquals(firstHalf.getFirst(), quarters.getFirst() + quarters.getLast(), .001);
            assertEquals(quarters.getLast(), eighths.getFirst() + eighths.getLast(), .001);
            assertNotEquals(quarters.getFirst(), eighths.getFirst());

            assertEquals(previous.sourceSha256(), result.sourceSha256());
            assertEquals("Synthetic accepted first page", result.pages().getFirst().blocks().getFirst().cleanText());
            var recovered = result.pages().get(1);
            assertEquals(2, recovered.page());
            assertEquals("Sec-12", recovered.label());
            assertEquals("pt", recovered.coordinateUnit());
            assertEquals(pageHeight, recovered.height());
            var blocks = recovered.blocks();
            assertEquals(List.of("p2-b1", "p2-b2", "p2-b3", "p2-b4"), blocks.stream().map(DocumentIngestionService.Block::id).toList());
            assertEquals(List.of("Retain upper quarter", "Recover lower quarter first", "Recover lower quarter second", "Keep original bottom"),
                    blocks.stream().map(DocumentIngestionService.Block::cleanText).toList());
            assertTileRect(blocks.getFirst(), 0, quarters.getFirst(), pageHeight);
            assertTileRect(blocks.get(1), quarters.getFirst(), eighths.getFirst(), pageHeight);
            assertTileRect(blocks.get(2), quarters.getFirst() + eighths.getFirst(), eighths.getLast(), pageHeight);
            assertTileRect(blocks.getLast(), firstHalf.getFirst(), firstHalf.get(1), pageHeight);
            assertTrue(result.text().endsWith("Page three top\n\nPage three bottom"));
            assertFalse(result.markdown().contains("Rejected first half"));
            assertFalse(result.markdown().contains("Rejected lower quarter"));
            assertEquals(1, DocumentExtractionStore.locate(result, "Recover lower quarter second").size());
            verify(cloud, times(3)).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    @Test void retainsTheOriginalPageWhenAdaptiveChildrenReachTheMinimumTileSize() throws Exception {
        assertAdaptiveBudget(101, List.of(4, 2, 2));
    }

    @Test void retainsTheOriginalPageWhenAdaptiveChildrenReachTheMaximumDepth() throws Exception {
        assertAdaptiveBudget(1025, List.of(4, 2, 2, 2, 2, 2));
    }

    @Test void neverReplaysAnAmbiguousAdaptiveRequestAndKeepsOtherRepairedPages() throws Exception {
        assertNoAdaptiveReplay(null);
    }

    @Test void rejectsMalformedAdaptiveResponseIndexesWithoutReplayingOrShiftingPages() throws Exception {
        var response = new DocumentDeepSeekOcrClient.Result(List.of(
                new DocumentDeepSeekOcrClient.Page(1, REGION + "Misaligned first part", "stop"),
                new DocumentDeepSeekOcrClient.Page(0, REGION + "Misaligned second part", "stop")));
        assertNoAdaptiveReplay(response);
    }

    @Test void adaptiveTextWithOutOfBoundsCoordinatesDoesNotInventAnOriginalRectangle() throws Exception {
        var original = pdf(405, true);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var replies = new DocumentDeepSeekOcrClient.Result(List.of(new DocumentDeepSeekOcrClient.Page(0,
                "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,1001]]<｜/box｜>\nRecognized text without valid coordinates", "stop"),
                new DocumentDeepSeekOcrClient.Page(1, REGION + "Recognized text with valid coordinates", "stop")));
        when(cloud.recognize(any(), eq("pdf"), any())).thenReturn(
                slicesWithTruncation(1, "Keep top", "Truncated bottom", "Page three top", "Page three bottom"), replies);

        var ingestion = ingestion(cloud);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original, 405), null));
            var page = result.pages().get(1);
            assertEquals(2, page.page());
            assertEquals("Recognized text without valid coordinates", page.blocks().get(1).cleanText());
            assertNull(page.blocks().get(1).rect());
            assertNotNull(page.blocks().getLast().rect());
            assertTrue(result.report().warnings().stream().anyMatch(warning -> warning.contains("版面坐标待核对")));
            verify(cloud, times(2)).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    @Test void multimodalFallbackSendsOnlyTheTerminalStripAndKeepsDeepSeekSiblings() throws Exception {
        var original = pdf(101, true);
        var first = previous(original);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var uploads = terminalBottomStrip(cloud);
        var vision = availableVision();
        when(vision.recognizePage(any(), any())).thenAnswer(call -> {
            byte[] png = call.getArgument(0);
            double expectedHeight = uploads.getLast().getLast();
            var raster = ImageIO.read(new ByteArrayInputStream(png));
            assertNotNull(raster);
            try {
                assertEquals(expectedHeight / 82, raster.getHeight() / (double) raster.getWidth(), .01);
                assertTrue(raster.getHeight() < raster.getWidth() / 4);
            } finally { raster.flush(); }
            return visionText("Multimodal recovered terminal text");
        });

        var ingestion = ingestion(cloud, vision);
        try {
            var progress = new ArrayList<DocumentIngestionService.Progress>();
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", first, progress::add));
            assertEquals(List.of(4, 2, 2), uploads.stream().map(List::size).toList());
            assertEquals(3, result.completedPages());
            assertFalse(result.report().partial());
            assertEquals(first.sourceSha256(), result.sourceSha256());
            assertEquals("Synthetic accepted first page", result.pages().getFirst().blocks().getFirst().cleanText());
            assertTrue(result.text().endsWith("Recovered page three top\n\nRecovered page three bottom"));
            assertTrue(first.pages().get(1).blocks().getFirst().rawText().contains("Original cutoff preview two"));

            var page = result.pages().get(1);
            assertEquals(2, page.page());
            assertEquals("Sec-12", page.label());
            assertEquals(DocumentIngestionService.DEEPSEEK_OCR_METHOD, page.method());
            var blocks = page.blocks();
            assertEquals(List.of("Keep DeepSeek top", "Keep DeepSeek upper quarter", "Keep DeepSeek upper eighth", "Multimodal recovered terminal text"),
                    blocks.stream().map(DocumentIngestionService.Block::cleanText).toList());
            assertEquals(List.of("p2-b1", "p2-b2", "p2-b3", "p2-b4-vision-fallback"),
                    blocks.stream().map(DocumentIngestionService.Block::id).toList());
            double tileHeight = uploads.getLast().getLast();
            assertTileRect(blocks.getLast(), 101 - tileHeight, tileHeight, 101);
            assertNull(blocks.getLast().confidence());
            var locations = DocumentExtractionStore.locate(result, "Multimodal recovered terminal text");
            assertEquals(1, locations.size());
            assertEquals(2, locations.getFirst().page());
            assertEquals(result.sourceSha256(), locations.getFirst().sourceRevision());
            assertArrayEquals(blocks.getLast().rect(), locations.getFirst().rect());
            assertEquals("p2-b4-vision-fallback", locations.getFirst().blockId());
            assertEquals(List.of(2), progress.stream().filter(value -> "fallback".equals(value.stage()))
                    .map(DocumentIngestionService.Progress::currentPage).distinct().toList());
            verify(vision).recognizePage(any(), any());
            verify(cloud, times(3)).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    @Test void multimodalRecoversAnEmptyDeepSeekResponseForANonblankStrip() throws Exception {
        var original = pdf(101, true);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            assertEquals(4, tileHeights(call.getArgument(0)).size());
            return new DocumentDeepSeekOcrClient.Result(List.of(
                    new DocumentDeepSeekOcrClient.Page(0, REGION + "Retain DeepSeek top", "stop"),
                    new DocumentDeepSeekOcrClient.Page(1, "", "stop"),
                    new DocumentDeepSeekOcrClient.Page(2, REGION + "Keep page three top", "stop"),
                    new DocumentDeepSeekOcrClient.Page(3, REGION + "Keep page three bottom", "stop")));
        });
        var vision = availableVision();
        when(vision.recognizePage(any(), any())).thenReturn(visionText("Recover the originally nonblank strip"));

        var ingestion = ingestion(cloud, vision);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original), null));
            assertEquals(3, result.completedPages());
            var blocks = result.pages().get(1).blocks();
            assertEquals(List.of("Retain DeepSeek top", "Recover the originally nonblank strip"),
                    blocks.stream().map(DocumentIngestionService.Block::cleanText).toList());
            assertEquals("p2-b2-vision-fallback", blocks.getLast().id());
            verify(cloud).recognize(any(), eq("pdf"), any());
            verify(vision).recognizePage(any(), any());
        } finally { ingestion.close(); }
    }

    @Test void unavailableMultimodalFallbackKeepsTheOriginalCutoff() throws Exception {
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", false));
        assertFailedVisionKeepsOriginal(vision);
        verify(vision, never()).recognizePage(any(), any());
    }

    @Test void failedMultimodalRequestKeepsTheOriginalCutoffAndIsNotReplayed() throws Exception {
        var vision = availableVision();
        when(vision.recognizePage(any(), any())).thenThrow(new IllegalStateException("Synthetic multimodal request failed"));
        assertFailedVisionKeepsOriginal(vision);
        verify(vision).recognizePage(any(), any());
    }

    @Test void multimodalCannotMarkAVisiblyNonblankStripBlank() throws Exception {
        var vision = availableVision();
        when(vision.recognizePage(any(), any())).thenReturn(new DocumentStructureClient.Result(1000, 1000, List.of(), List.of()));
        assertFailedVisionKeepsOriginal(vision);
        verify(vision).recognizePage(any(), any());
    }

    @Test void physicallyBlankStripsNeverContributeCloudTextOrInvokeMultimodal() throws Exception {
        var original = pdf(70, false);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(any(), eq("pdf"), any())).thenReturn(slices(
                "Invented text on blank top of two", "Real second-page bottom", "Invented text on blank top of three", "Real third-page bottom"));
        var vision = availableVision();
        var ingestion = ingestion(cloud, vision);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original, 70), null));
            assertEquals(3, result.completedPages());
            assertEquals("Synthetic accepted first page\n\nReal second-page bottom\n\nReal third-page bottom", result.text());
            assertFalse(result.markdown().contains("Invented text"));
            verify(cloud).recognize(any(), eq("pdf"), any());
            verify(vision, never()).recognizePage(any(), any());
        } finally { ingestion.close(); }
    }

    private void assertFailedVisionKeepsOriginal(DocumentVisionClient vision) throws Exception {
        var original = pdf(101, true);
        var first = previous(original);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var uploads = terminalBottomStrip(cloud);
        var ingestion = ingestion(cloud, vision);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", first, null));
            assertPreservedCutoffAndRecoveredOtherPage(result);
            assertEquals(first.sourceSha256(), result.sourceSha256());
            assertFalse(result.markdown().contains("Keep DeepSeek top"));
            assertEquals(List.of(4, 2, 2), uploads.stream().map(List::size).toList());
            verify(cloud, times(3)).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    private static List<List<Double>> terminalBottomStrip(DocumentDeepSeekOcrClient cloud) {
        var uploads = new ArrayList<List<Double>>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            uploads.add(tileHeights(call.getArgument(0)));
            return switch (uploads.size()) {
                case 1 -> slicesWithTruncation(1, "Keep DeepSeek top", "Truncated bottom", "Recovered page three top", "Recovered page three bottom");
                case 2 -> slicesWithTruncation(1, "Keep DeepSeek upper quarter", "Truncated lower quarter");
                case 3 -> slicesWithTruncation(1, "Keep DeepSeek upper eighth", "Truncated lower eighth");
                default -> throw new AssertionError("The terminal DeepSeek strip must not be resubmitted");
            };
        });
        return uploads;
    }

    private void assertAdaptiveBudget(double pageHeight, List<Integer> expectedRequests) throws Exception {
        var original = pdf(pageHeight, true);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var uploads = new ArrayList<List<Double>>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            uploads.add(tileHeights(call.getArgument(0)));
            if (uploads.size() > expectedRequests.size()) throw new AssertionError("Repeated truncation must have a bounded fallback");
            return uploads.size() == 1
                    ? slicesWithTruncation(0, "Still truncated", "Nonfinal sibling", "Recovered page three top", "Recovered page three bottom")
                    : slicesWithTruncation(0, "Still truncated", "Nonfinal sibling");
        });

        var ingestion = ingestion(cloud);
        try {
            var initial = previous(original, pageHeight);
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", initial, null));
            assertEquals(expectedRequests, uploads.stream().map(List::size).toList());
            for (int index = 1; index < uploads.size(); index++) {
                var children = uploads.get(index);
                assertEquals(uploads.get(index - 1).getFirst(), children.getFirst() + children.getLast(), .002);
            }
            assertPreservedCutoffAndRecoveredOtherPage(result);
            assertTrue(result.report().warnings().stream().anyMatch(warning -> warning.contains("局部细分上限")));
            assertFalse(result.markdown().contains("Nonfinal sibling"));
            verify(cloud, times(expectedRequests.size())).recognize(any(), eq("pdf"), any());
        } finally { ingestion.close(); }
    }

    private void assertNoAdaptiveReplay(DocumentDeepSeekOcrClient.Result invalidResponse) throws Exception {
        double pageHeight = 405;
        var original = pdf(pageHeight, true);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var sizes = new ArrayList<Integer>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            sizes.add(tileHeights(call.getArgument(0)).size());
            if (sizes.size() == 1)
                return slicesWithTruncation(1, "Nonfinal sibling", "Still truncated", "Recovered page three top", "Recovered page three bottom");
            if (sizes.size() > 2) throw new AssertionError("An ambiguous or malformed attempt must never be replayed");
            if (invalidResponse != null) return invalidResponse;
            throw new IllegalStateException("Synthetic provider timeout");
        });

        var vision = availableVision();
        var ingestion = ingestion(cloud, vision);
        try {
            var result = DocumentMarkdownWriter.render(ingestion.extractWithDeepSeekOcr(original, "pdf", previous(original, pageHeight), null));
            assertEquals(List.of(4, 2), sizes);
            assertPreservedCutoffAndRecoveredOtherPage(result);
            assertFalse(result.markdown().contains("Misaligned"));
            assertFalse(result.markdown().contains("Nonfinal sibling"));
            verify(cloud, times(2)).recognize(any(), eq("pdf"), any());
            verify(vision, never()).recognizePage(any(), any());
        } finally { ingestion.close(); }
    }

    private static void assertPreservedCutoffAndRecoveredOtherPage(DocumentIngestionService.Extraction result) {
        assertEquals(2, result.completedPages());
        assertEquals(1, result.report().rejectedPages());
        assertTrue(result.report().partial());
        assertTrue(result.markdown().contains("Original cutoff preview two"));
        assertFalse(result.text().contains("Original cutoff preview two"));
        assertTrue(result.text().endsWith("Recovered page three top\n\nRecovered page three bottom"));
    }

    private static List<Double> tileHeights(Path upload) throws Exception {
        try (var document = Loader.loadPDF(upload.toFile())) {
            var heights = new ArrayList<Double>();
            for (var page : document.getPages()) heights.add((double) page.getCropBox().getHeight());
            return heights;
        }
    }

    private static void assertTileRect(DocumentIngestionService.Block block, double offset, double height, double fullHeight) {
        assertEquals(fullHeight, block.height());
        assertArrayEquals(new double[]{8.2, offset + height * .2, 57.4, offset + height * .8}, block.rect(), .002);
    }

    private Path pdf() throws Exception {
        return pdf(101, false);
    }

    private Path pdf(double height, boolean allTilesHaveContent) throws Exception {
        var file = temp.resolve("synthetic.pdf");
        try (var document = new PDDocument()) {
            for (int index = 0; index < 3; index++) {
                var page = new PDPage(new PDRectangle(82, (float) height));
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    if (allTilesHaveContent) content.addRect(12, 0, 40, (float) height);
                    else {
                        content.addRect(12, 12, 40, 20);
                        content.addRect(12, 70, 40, 20);
                    }
                    content.fill();
                }
            }
            var labels = new PDPageLabels(document);
            var range = new PDPageLabelRange();
            range.setPrefix("Sec-");
            range.setStyle(PDPageLabelRange.STYLE_DECIMAL);
            range.setStart(11);
            labels.setLabelItem(0, range);
            document.getDocumentCatalog().setPageLabels(labels);
            document.save(file.toFile());
        }
        return file;
    }

    private DocumentIngestionService.Extraction previous(Path original) throws Exception {
        return previous(original, 101);
    }

    private DocumentIngestionService.Extraction previous(Path original, double height) throws Exception {
        String text = "Synthetic accepted first page";
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));
        var pages = List.of(saved(1, text, false, height), saved(2, "Original cutoff preview two", true, height),
                saved(3, "Original cutoff preview three", true, height));
        var report = new DocumentIngestionService.QualityReport(3, 3, 3, 2, null,
                List.of("第 2 页存在未通过质量门槛的块：deepseek_ocr_truncated", "第 3 页没有通过质量校验的正文"), false, true);
        return new DocumentIngestionService.Extraction("ok", text, text.length(), null, hash,
                DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION, pages, report);
    }

    private static DocumentIngestionService.Page saved(int number, String text, boolean truncated, double height) {
        var page = DocumentDeepSeekOcrPages.parse(number, 82, height, "pt", REGION + text, truncated).page();
        return new DocumentIngestionService.Page(number, page.width(), page.height(), page.coordinateUnit(), page.method(),
                page.blocks(), "Sec-" + (10 + number));
    }

    private static DocumentDeepSeekOcrClient.Result slices(String... content) {
        return slicesWithTruncation(-1, content);
    }

    private static DocumentDeepSeekOcrClient.Result slicesWithTruncation(int truncatedIndex, String... content) {
        var pages = new ArrayList<DocumentDeepSeekOcrClient.Page>();
        for (int index = 0; index < content.length; index++)
            pages.add(new DocumentDeepSeekOcrClient.Page(index, REGION + content[index], index == truncatedIndex ? "length" : "stop"));
        return new DocumentDeepSeekOcrClient.Result(pages);
    }

    private static DocumentIngestionService ingestion(DocumentDeepSeekOcrClient cloud) {
        return ingestion(cloud, null);
    }

    private static DocumentIngestionService ingestion(DocumentDeepSeekOcrClient cloud, DocumentVisionClient vision) {
        return new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), null, vision, cloud);
    }

    private static DocumentVisionClient availableVision() {
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        return vision;
    }

    private static DocumentStructureClient.Result visionText(String text) {
        var block = new DocumentStructureClient.Block("para", text, new double[]{100, 200, 700, 800}, null, 0, List.of(), "");
        return new DocumentStructureClient.Result(1000, 1000, List.of(block), List.of());
    }
}
