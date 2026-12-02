package org.dyh.learnhub.service;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDPageLabelRange;
import org.apache.pdfbox.pdmodel.common.PDPageLabels;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import javax.imageio.IIOImage;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentIngestionServiceTest {
    @TempDir Path temp;

    private Path image() throws Exception {
        Path path = temp.resolve("synthetic.png");
        ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "png", path.toFile());
        return path;
    }

    private DocumentOcrClient client(List<DocumentOcrClient.Block> blocks) {
        var client = mock(DocumentOcrClient.class);
        when(client.configured()).thenReturn(true);
        when(client.recognize(any(), any())).thenAnswer(call -> {
            BufferedImage bitmap = ImageIO.read(new ByteArrayInputStream(call.getArgument(0)));
            return new DocumentOcrClient.Result("tesseract", "synthetic", bitmap.getWidth(), bitmap.getHeight(), blocks, List.of());
        });
        return client;
    }

    private DocumentOcrClient.Block block(String text, double confidence) {
        return new DocumentOcrClient.Block("b1", "paragraph", text, new double[]{0, 0, 100, 50}, confidence, 2);
    }

    @Test void localStructuredOcrAndCloudOcrCanRecognizeDifferentFilesAtTheSameTime() throws Exception {
        Path local = image();
        Path remote = Files.copy(local, temp.resolve("synthetic-cloud.png"));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var structure = mock(DocumentStructureClient.class);
        when(structure.configured()).thenReturn(true);
        when(structure.recognize(any(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return new DocumentStructureClient.Result(120, 80, List.of(new DocumentStructureClient.Block(
                    "para", "Synthetic local paragraph", new double[]{0, 0, 100, 50}, .98, 0, List.of(), "")), List.of());
        });
        var deepSeek = mock(DocumentDeepSeekOcrClient.class);
        when(deepSeek.recognize(eq(remote), eq("png"), any())).thenReturn(new DocumentDeepSeekOcrClient.Result(List.of(
                new DocumentDeepSeekOcrClient.Page(0, "Synthetic cloud paragraph", "stop"))));
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), structure, null, deepSeek);
        try (var service = closeable(ingestion); var caller = Executors.newSingleThreadExecutor()) {
            var localResult = caller.submit(() -> ingestion.extractStructured(local, "png"));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                var cloudResult = ingestion.extractWithDeepSeekOcr(remote, "png", null, null);
                assertEquals("ok", cloudResult.status());
                assertEquals("Synthetic cloud paragraph", cloudResult.text());
                assertFalse(localResult.isDone());
            } finally { release.countDown(); }
            assertEquals("Synthetic local paragraph", localResult.get(5, TimeUnit.SECONDS).text());
        }
    }

    @Test void deepSeekUsesTheOriginalPdfThenSendsOnlyIncompletePagesWithOriginalCoordinates() throws Exception {
        Path source = temp.resolve("deepseek-synthetic.pdf");
        try (var pdf = new PDDocument()) {
            for (int index = 0; index < 2; index++) {
                var page = new PDPage(new PDRectangle(600, 800));
                if (index == 1) page.setRotation(90);
                pdf.addPage(page);
                try (var content = new PDPageContentStream(pdf, page)) {
                    content.addRect(10, 20, 50, 100);
                    content.addRect(450, 20, 50, 100);
                    content.stroke();
                }
            }
            pdf.save(source.toFile());
        }
        String region = "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,800]]<｜/box｜>\n";
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(eq(source), eq("pdf"), any())).thenReturn(new DocumentDeepSeekOcrClient.Result(List.of(
                new DocumentDeepSeekOcrClient.Page(0, region + "合成正文保留", "stop"),
                new DocumentDeepSeekOcrClient.Page(1, region + "截断时可读的文字", "length"))));
        var retries = new AtomicInteger();
        double[] split = new double[1];
        when(cloud.recognize(argThat(path -> path != null && !path.equals(source)), eq("pdf"), any())).thenAnswer(call -> {
            Path subset = call.getArgument(0);
            try (var pdf = org.apache.pdfbox.Loader.loadPDF(subset.toFile())) {
                assertEquals(2, pdf.getNumberOfPages());
                var top = pdf.getPage(0);
                var bottom = pdf.getPage(1);
                assertEquals(0, top.getRotation());
                assertEquals(800, top.getCropBox().getWidth());
                assertEquals(800, bottom.getCropBox().getWidth());
                int topPixels = imageHeight(top);
                int bottomPixels = imageHeight(bottom);
                split[0] = 600.0 * topPixels / (topPixels + bottomPixels);
                assertEquals(split[0], top.getCropBox().getHeight(), .001);
                assertEquals(600 - split[0], bottom.getCropBox().getHeight(), .001);
            }
            boolean firstRepair = retries.getAndIncrement() == 0;
            return new DocumentDeepSeekOcrClient.Result(List.of(
                    new DocumentDeepSeekOcrClient.Page(0, region + "第二页上半识别完成", "stop"),
                    new DocumentDeepSeekOcrClient.Page(1, firstRepair ? "" : region + "第二页下半识别完成", "stop")));
        });
        var local = mock(DocumentOcrClient.class);
        var vision = mock(DocumentVisionClient.class);
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), local, null, vision, cloud))) {
            var first = DocumentMarkdownWriter.render(service.value().extractWithDeepSeekOcr(source, "pdf", null, null));
            assertEquals(DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION, first.pipelineVersion());
            assertEquals(1, first.completedPages());
            assertTrue(first.report().partial());
            assertTrue(first.markdown().contains("截断时可读的文字"));
            assertFalse(first.text().contains("截断时可读的文字"));
            assertFalse(first.text().contains("第二页上半识别完成"));
            assertEquals(1, first.report().warnings().stream().filter(w -> w.startsWith("第 2 页 DeepSeek OCR 上下半页补扫")).count());

            var complete = DocumentMarkdownWriter.render(service.value().extractWithDeepSeekOcr(source, "pdf", first, null));
            assertEquals(first.sourceSha256(), complete.sourceSha256());
            assertEquals(2, complete.completedPages());
            assertFalse(complete.report().partial());
            assertTrue(complete.text().contains("合成正文保留"));
            assertTrue(complete.text().contains("第二页上半识别完成"));
            assertTrue(complete.text().contains("第二页下半识别完成"));
            var blocks = complete.pages().get(1).blocks();
            assertEquals(List.of("p2-b1", "p2-b2"), blocks.stream().map(DocumentIngestionService.Block::id).toList());
            assertArrayEquals(new double[]{80, split[0] * .2, 560, split[0] * .8}, blocks.getFirst().rect(), .001);
            assertArrayEquals(new double[]{80, split[0] + (600 - split[0]) * .2, 560, split[0] + (600 - split[0]) * .8}, blocks.getLast().rect(), .001);
            assertTrue(complete.markdown().contains("source-page-2"));
            assertTrue(Files.isRegularFile(source));
            verify(cloud, times(1)).recognize(eq(source), eq("pdf"), any());
            verify(cloud, times(3)).recognize(any(), eq("pdf"), any());
            verifyNoInteractions(local);
            verify(vision).capabilities();
            verify(vision, never()).recognizePage(any(), any());
        }
    }

    private static int imageHeight(PDPage page) throws java.io.IOException {
        var resources = page.getResources();
        return ((PDImageXObject) resources.getXObject(resources.getXObjectNames().iterator().next())).getHeight();
    }

    @Test void deepSeekOfficeUsesRecognitionPagesWithoutNativeCropAnchors() throws Exception {
        Path source = temp.resolve("synthetic.docx");
        try (var word = new org.apache.poi.xwpf.usermodel.XWPFDocument();
             var output = Files.newOutputStream(source)) {
            word.createParagraph().createRun().setText("合成 Word");
            word.write(output);
        }
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        when(cloud.recognize(eq(source), eq("docx"), any())).thenReturn(new DocumentDeepSeekOcrClient.Result(List.of(
                new DocumentDeepSeekOcrClient.Page(0, "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,800]]<｜/box｜>\n合成 Word", "stop"))));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud))) {
            var result = DocumentMarkdownWriter.render(service.value().extractWithDeepSeekOcr(source, "docx", null, null));
            assertEquals(1, result.completedPages());
            assertEquals("normalized", result.pages().getFirst().coordinateUnit());
            assertTrue(result.markdown().contains("DeepSeek 识别第 1 页"));
            assertFalse(result.markdown().contains("source-page-1"));
        }
    }

    @Test void deepSeekBatchesLongPdfsAndKeepsAcceptedPagesAfterAnUncertainFailure() throws Exception {
        Path source = deepSeekPdfFixture("deepseek-long.pdf", 62, 61, 2, 0);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        List<List<Integer>> requested = new ArrayList<>();
        List<Path> temporary = new ArrayList<>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            Path submitted = call.getArgument(0);
            assertNotEquals(source, submitted);
            temporary.add(submitted);
            var numbers = deepSeekFixturePages(submitted);
            requested.add(numbers);
            if (requested.size() == 2) throw new IllegalStateException("DeepSeek OCR 请求超时，请缩小文件范围后重试");
            return deepSeekFixtureResult(numbers);
        });

        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud))) {
            var progress = new ArrayList<DocumentIngestionService.Progress>();
            var first = service.value().extractWithDeepSeekOcr(source, "pdf", null, progress::add);
            assertEquals(List.of(IntStream.rangeClosed(1, 60).boxed().toList(), List.of(61, 62)), requested);
            assertTrue(first.report().partial());
            assertEquals(62, first.report().totalPages());
            assertEquals(60, first.completedPages());
            assertEquals("blank", first.pages().get(1).method());
            assertEquals("synthetic-2", first.pages().get(1).label());
            assertTrue(progress.stream().anyMatch(event -> event.completedPages() == 60 && event.currentPage() == 60));

            var resumed = service.value().extractWithDeepSeekOcr(source, "pdf", first, null);
            assertEquals(List.of(61, 62), requested.getLast());
            assertEquals(3, requested.size());
            assertEquals(first.sourceSha256(), resumed.sourceSha256());
            assertEquals(62, resumed.completedPages());
            assertFalse(resumed.report().partial());
            var rotated = resumed.pages().get(60);
            assertEquals(61, rotated.page());
            assertEquals("synthetic-61", rotated.label());
            assertArrayEquals(new double[]{70, 112.2, 490, 448.8}, rotated.blocks().getFirst().rect(), .001);
            assertTrue(Files.isRegularFile(source));
            assertTrue(temporary.stream().noneMatch(Files::exists));
        }
    }

    @Test void deepSeekRetriesOnlyEmptyAndOmittedPagesUntilTheyPass() throws Exception {
        Path source = deepSeekPdfFixture("deepseek-missing-pages.pdf", 5, 2, 5, 0);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        List<List<Integer>> requested = new ArrayList<>();
        AtomicInteger secondPageRetries = new AtomicInteger();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            var numbers = deepSeekFixturePages(call.getArgument(0));
            requested.add(numbers);
            if (requested.size() == 1) {
                assertEquals(List.of(1, 2, 3, 4, 5), numbers);
                return deepSeekFixtureResult(numbers.subList(0, 3), 2);
            }
            if (List.of(2).equals(numbers))
                return deepSeekFixtureResult(numbers, secondPageRetries.incrementAndGet() < 3 ? 2 : -1);
            assertEquals(List.of(4), numbers, "no accepted page should be submitted again");
            return deepSeekFixtureResult(numbers);
        });

        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud))) {
            var result = service.value().extractWithDeepSeekOcr(source, "pdf", null, null);
            assertEquals(5, requested.size());
            assertEquals(3, requested.stream().filter(List.of(2)::equals).count());
            assertEquals(1, requested.stream().filter(List.of(4)::equals).count());
            assertEquals(5, result.completedPages());
            assertEquals(0, result.report().rejectedPages());
            assertFalse(result.report().partial(), "recovered pages should not leave stale failure flags");
            assertFalse(result.report().warnings().stream().anyMatch(warning -> warning.contains("缺页待继续")
                    || warning.contains("没有通过质量校验")));
            assertEquals(List.of(1, 2, 3, 4, 5), result.pages().stream().map(DocumentIngestionService.Page::page).toList());
            assertEquals("blank", result.pages().getLast().method());
            assertTrue(result.text().contains("合成第 1 页结果"));
            assertTrue(result.text().contains("合成第 3 页结果"));
            var recovered = result.pages().get(1);
            assertEquals("synthetic-2", recovered.label());
            assertEquals("合成第 2 页结果", recovered.blocks().getFirst().cleanText());
            assertArrayEquals(new double[]{70, 100.4, 490, 401.6}, recovered.blocks().getFirst().rect(), .001);
        }
    }

    @Test void deepSeekStopsAfterThreeRetryAttemptsAndReportsTheUnresolvedPage() throws Exception {
        Path source = deepSeekPdfFixture("deepseek-retry-exhausted.pdf", 3, 0, 0, 0);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        List<List<Integer>> requested = new ArrayList<>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            var numbers = deepSeekFixturePages(call.getArgument(0));
            requested.add(numbers);
            return deepSeekFixtureResult(numbers, 2);
        });

        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud))) {
            var result = service.value().extractWithDeepSeekOcr(source, "pdf", null, null);
            assertEquals(List.of(List.of(1, 2, 3), List.of(2), List.of(2), List.of(2)), requested);
            assertEquals(2, result.completedPages());
            assertEquals(1, result.report().rejectedPages());
            assertTrue(result.report().partial());
            assertTrue(result.report().warnings().stream().anyMatch(warning -> warning.startsWith("第 2 页")
                    && warning.contains("自动重试 3 次后仍未通过")));
            assertTrue(result.text().contains("合成第 1 页结果"));
            assertTrue(result.text().contains("合成第 3 页结果"));
            assertTrue(Files.isRegularFile(source));
        }
    }

    @Test void deepSeekMeasuresGeneratedPdfBatchesBeforeUploading() throws Exception {
        long limit = 12_000L;
        Path source = deepSeekPdfFixture("deepseek-byte-budget.pdf", 4, 0, 0, 7_000);
        assertTrue(Files.size(source) > limit);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        List<List<Integer>> requested = new ArrayList<>();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            Path submitted = call.getArgument(0);
            assertNotEquals(source, submitted);
            assertTrue(Files.size(submitted) <= limit, "no locally oversized PDF is sent to the provider");
            var numbers = deepSeekFixturePages(submitted);
            requested.add(numbers);
            return deepSeekFixtureResult(numbers);
        });

        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud, limit))) {
            var result = service.value().extractWithDeepSeekOcr(source, "pdf", null, null);
            assertEquals(List.of(1, 2, 3, 4), requested.stream().flatMap(List::stream).toList());
            assertTrue(requested.size() > 1);
            assertEquals(4, result.completedPages());
            assertFalse(result.report().partial());
        }
    }

    @Test void deepSeek413SplitsTheBatchAndRendersOnlyTheUnsendablePage() throws Exception {
        Path source = deepSeekPdfFixture("deepseek-http-413.pdf", 3, 2, 0, 0);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        List<List<Integer>> requested = new ArrayList<>();
        List<Path> temporary = new ArrayList<>();
        AtomicInteger imageUploads = new AtomicInteger();
        when(cloud.recognize(any(), eq("pdf"), any())).thenAnswer(call -> {
            Path submitted = call.getArgument(0);
            if (!submitted.equals(source)) temporary.add(submitted);
            var numbers = deepSeekFixturePages(submitted);
            requested.add(numbers);
            if (numbers.contains(2)) throw new DocumentDeepSeekOcrClient.FileTooLarge();
            return deepSeekFixtureResult(numbers);
        });
        when(cloud.recognize(any(), eq("png"), any())).thenAnswer(call -> {
            Path submitted = call.getArgument(0);
            temporary.add(submitted);
            var raster = ImageIO.read(submitted.toFile());
            try {
                assertTrue(raster.getWidth() > raster.getHeight(), "render the original rotation before submitting the page");
                assertTrue((long) raster.getWidth() * raster.getHeight() <= DocumentVisionClient.MAX_IMAGE_PIXELS);
            } finally { raster.flush(); }
            if (imageUploads.incrementAndGet() == 1) throw new DocumentDeepSeekOcrClient.FileTooLarge();
            return deepSeekFixtureResult(List.of(2));
        });

        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class),
                null, null, cloud))) {
            var first = service.value().extractWithDeepSeekOcr(source, "pdf", null, null);
            assertEquals(List.of(List.of(1, 2, 3), List.of(1), List.of(2, 3), List.of(2), List.of(3)), requested);
            assertEquals(List.of(1, 3), first.pages().stream().map(DocumentIngestionService.Page::page).toList());
            assertTrue(first.report().warnings().stream().anyMatch(warning -> warning.contains("第 2 页单页 PDF 和转换后的图片均超出")));
            assertTrue(first.report().partial());

            var resumed = service.value().extractWithDeepSeekOcr(source, "pdf", first, null);
            assertEquals(List.of(2), requested.getLast());
            assertEquals(6, requested.size());
            assertEquals(2, imageUploads.get());
            assertEquals(3, resumed.completedPages());
            assertFalse(resumed.report().partial());
            var rotated = resumed.pages().get(1);
            assertEquals("pt", rotated.coordinateUnit());
            assertEquals("synthetic-2", rotated.label());
            assertArrayEquals(new double[]{70, 100.4, 490, 401.6}, rotated.blocks().getFirst().rect(), .001);
            assertTrue(temporary.stream().noneMatch(Files::exists));
        }
    }

    private Path deepSeekPdfFixture(String filename, int total, int rotated, int blank, int paddingBytes) throws Exception {
        Path source = temp.resolve(filename);
        try (var pdf = new PDDocument()) {
            for (int number = 1; number <= total; number++) {
                var page = new PDPage(new PDRectangle(500 + number, 700));
                if (number == rotated) page.setRotation(90);
                pdf.addPage(page);
                if (number != blank) {
                    try (var content = new PDPageContentStream(pdf, page)) {
                        content.addRect(10, 20, 50, 100);
                        content.stroke();
                    }
                }
                if (number <= 2 && paddingBytes > 0) {
                    var padding = new PDStream(pdf);
                    page.getCOSObject().setItem(COSName.getPDFName("SyntheticPadding"), padding);
                    try (var output = padding.createOutputStream()) { output.write(new byte[paddingBytes]); }
                }
            }
            var labels = new PDPageLabels(pdf);
            var range = new PDPageLabelRange();
            range.setStyle(PDPageLabelRange.STYLE_DECIMAL);
            range.setPrefix("synthetic-");
            labels.setLabelItem(0, range);
            pdf.getDocumentCatalog().setPageLabels(labels);
            pdf.save(source.toFile());
        }
        return source;
    }

    private static List<Integer> deepSeekFixturePages(Path source) throws Exception {
        try (var pdf = org.apache.pdfbox.Loader.loadPDF(source.toFile())) {
            return IntStream.range(0, pdf.getNumberOfPages())
                    .mapToObj(index -> Math.round(pdf.getPage(index).getMediaBox().getWidth()) - 500).toList();
        }
    }

    private static DocumentDeepSeekOcrClient.Result deepSeekFixtureResult(List<Integer> numbers) {
        return deepSeekFixtureResult(numbers, -1);
    }

    private static DocumentDeepSeekOcrClient.Result deepSeekFixtureResult(List<Integer> numbers, int emptyPage) {
        String region = "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,800]]<｜/box｜>\n";
        return new DocumentDeepSeekOcrClient.Result(IntStream.range(0, numbers.size())
                .mapToObj(index -> {
                    int number = numbers.get(index);
                    return new DocumentDeepSeekOcrClient.Page(index, number == emptyPage ? "" : region + "合成第 " + number + " 页结果", "stop");
                })
                .toList());
    }

    @Test void visionReadsWholePageWithoutOcrAndOnlyResumesItsOwnPipeline() throws Exception {
        Path path = temp.resolve("vision-page.pdf");
        try (PDDocument pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(600, 800));
            page.setRotation(90);
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 500);
                content.showText("Original text layer of the synthetic page.");
                content.endText();
            }
            pdf.save(path.toFile());
        }
        var basic = mock(DocumentOcrClient.class);
        var structure = mock(DocumentStructureClient.class);
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(vision.recognizePage(any(), any())).thenAnswer(call -> {
            byte[] raster = call.getArgument(0);
            DocumentVisionClient.validatePng(raster);
            return new DocumentStructureClient.Result(1000, 1000, List.of(
                    new DocumentStructureClient.Block("heading", "Synthetic visual heading", new double[]{100, 200, 400, 300},
                            null, 2, List.of(), ""),
                    new DocumentStructureClient.Block("formula", "", new double[]{200, 400, 650, 450},
                            null, 0, List.of(), "x=2")), List.of());
        });
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), basic, structure, vision);
        try (var service = closeable(ingestion)) {
            var nativeText = ingestion.extract(path, "pdf", false, null, null);
            var recognized = ingestion.extractWithVision(path, "pdf", nativeText, null);
            assertEquals("ok", recognized.status());
            assertEquals(DocumentIngestionService.VISION_PIPELINE_VERSION, recognized.pipelineVersion());
            assertEquals(0, recognized.report().ocrPages());
            assertEquals("Synthetic visual heading", recognized.text());
            var page = recognized.pages().getFirst();
            assertEquals("vision", page.method());
            assertArrayEquals(new double[]{80, 120, 320, 180}, page.blocks().getFirst().rect(), .001);
            assertEquals("needs_review", page.blocks().getLast().latexStatus());
            assertFalse(page.blocks().getLast().indexed());
            var resumed = ingestion.extractWithVision(path, "pdf", recognized, null);
            assertEquals(recognized.text(), resumed.text());
            verify(vision, times(1)).recognizePage(any(), any());
            verifyNoInteractions(basic, structure);
        }
    }

    @Test void failedVisionPageLeavesNoUsableTextAndNeverFallsBackToOcr() throws Exception {
        var basic = mock(DocumentOcrClient.class);
        var structure = mock(DocumentStructureClient.class);
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(vision.recognizePage(any(), any())).thenThrow(new IllegalStateException("多模态识别结果待核对，未采纳本页文字"));
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), basic, structure, vision);
        try (var service = closeable(ingestion)) {
            var result = ingestion.extractWithVision(image(), "png", null, null);
            assertEquals("failed", result.status());
            assertEquals("", result.text());
            assertEquals(0, result.completedPages());
            assertTrue(result.report().partial());
            assertTrue(result.error().contains("未采纳"));
            verifyNoInteractions(basic, structure);
        }
    }

    @Test void structuredFiguresKeepTheirCropsAndIgnoreAnyImageQuestionText() throws Exception {
        String question = "1. 比较图中两个合成样品。\nA. 样品一\nB. 样品二";
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(vision.recognizePage(any(), any())).thenReturn(new DocumentStructureClient.Result(1000, 1000, List.of(
                new DocumentStructureClient.Block("figure", "", new double[]{100, 100, 800, 500}, null, 0, List.of(), "", "", question),
                new DocumentStructureClient.Block("figure", "", new double[]{100, 500, 800, 950}, null, 0, List.of(), "")), List.of()));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), null, vision))) {
            var result = service.value().extractWithVision(image(), "png", null, null);
            var blocks = result.pages().getFirst().blocks();
            assertTrue(result.text().isEmpty());
            assertTrue(blocks.stream().allMatch(block -> !block.indexed() && "non_text".equals(block.quality())));
            assertTrue(blocks.stream().allMatch(block -> block.rawText().isEmpty() && block.cleanText().isEmpty()));
            assertNull(blocks.getFirst().presentation());
            assertArrayEquals(new double[]{12, 8, 96, 40}, blocks.getFirst().rect(), .001);
            assertFalse(blocks.getLast().indexed());
            assertNull(blocks.getLast().presentation());
        }
    }

    @Test void visionCodePreservesLiteralSourceAndUsesExistingMarkdownProjection() throws Exception {
        String java = "    if (left < right) {\n\tString marker = \"" + "`".repeat(3) + "\";  \n\n    }";
        String html = "  <div class=\"sample\">\n    <script>console.log(\"example\")</script>\n  </div>";
        String sql = "SELECT id\n    FROM example\n    WHERE id >= 10;";
        String closingBrace = "\t}";
        var sources = List.of(java, html, sql, closingBrace);
        var languages = List.of("java", "html", "sql", "");
        var recognized = IntStream.range(0, sources.size()).mapToObj(index -> new DocumentStructureClient.Block(
                "code", sources.get(index), new double[]{100, 100+200*index, 900, 280+200*index},
                null, 0, List.of(), "", languages.get(index))).toList();
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(vision.recognizePage(any(), any())).thenReturn(
                new DocumentStructureClient.Result(1000, 1000, recognized, List.of()));
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), null, vision);
        try (var service = closeable(ingestion)) {
            var rendered = DocumentMarkdownWriter.render(ingestion.extractWithVision(image(), "png", null, null));
            var blocks = rendered.pages().getFirst().blocks();
            assertEquals(4, blocks.size());
            assertEquals("ok", rendered.status());
            assertArrayEquals(new double[]{12, 8, 108, 22.4}, blocks.getFirst().rect(), .001);
            for (int index = 0; index < blocks.size(); index++) {
                var block = blocks.get(index);
                String fence = "`".repeat(index == 0 ? 4 : 3);
                String expected = fence + languages.get(index) + "\n" + sources.get(index) + "\n" + fence;
                assertEquals("code", block.type());
                assertEquals(sources.get(index), block.rawText());
                assertEquals(sources.get(index), block.cleanText());
                assertTrue(block.indexed());
                assertEquals(expected, rendered.markdown().substring(block.markdownStart(), block.markdownEnd()));
                assertEquals(expected, rendered.text().substring(block.start(), block.end()));
            }
        }
    }

    @Test void visionUsesExistingMarkdownReaderForRichTablesAndFormattedText() throws Exception {
        double[] tableArea = {100, 100, 900, 400};
        var table = new DocumentStructureClient.Block("table", "", tableArea, null, 0,
                List.of(List.of("样品 **分组**", ""), List.of("甲\n乙", "$x^2$ 与 H<sub>2</sub>O"), List.of("", "`<sup>`")),
                "", "", null, 1, List.of(new DocumentStructureClient.TableMerge(0, 0, 1, 2),
                new DocumentStructureClient.TableMerge(1, 0, 2, 1)), "表 1 合成样品");
        String formatted = "3. **测试**\n   - `int x`\n\n> 可见引文[^p1-1] H<sub>2</sub>O\n\n[^p1-1]: 合成注释";
        var section = new DocumentStructureClient.Block("markdown", formatted, new double[]{100, 450, 900, 700},
                null, 0, List.of(), "");
        var divider = new DocumentStructureClient.Block("markdown", "---", new double[]{100, 740, 900, 770},
                null, 0, List.of(), "");
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(vision.recognizePage(any(), any())).thenReturn(
                new DocumentStructureClient.Result(1000, 1000, List.of(table, section, divider), List.of()));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), null, vision))) {
            var rendered = DocumentMarkdownWriter.render(service.value().extractWithVision(image(), "png", null, null));
            var blocks = rendered.pages().getFirst().blocks();
            var tableBlock = blocks.getFirst();
            assertEquals("<table><caption>表 1 合成样品</caption><thead><tr><th colspan=\"2\">样品 **分组**</th></tr></thead>"
                    + "<tbody><tr><td rowspan=\"2\">甲<br>乙</td><td>$x^2$ 与 H<sub>2</sub>O</td></tr>"
                    + "<tr><td>`&lt;sup&gt;`</td></tr></tbody></table>",
                    rendered.markdown().substring(tableBlock.markdownStart(), tableBlock.markdownEnd()));
            assertTrue(tableBlock.indexed());
            assertArrayEquals(new double[]{12, 8, 108, 32}, tableBlock.rect(), .001);
            var sectionBlock = blocks.get(1);
            assertEquals(formatted, rendered.markdown().substring(sectionBlock.markdownStart(), sectionBlock.markdownEnd()));
            assertTrue(rendered.text().substring(sectionBlock.start(), sectionBlock.end()).contains("合成注释"));
            assertEquals("---", blocks.getLast().markdown());
            assertFalse(blocks.getLast().indexed());
            assertFalse(rendered.report().partial());
        }
    }

    @Test void visionCannotMarkVisibleContentBlankAndFiguresRemainUnindexed() throws Exception {
        Path withContent = temp.resolve("content.png");
        var bitmap = new BufferedImage(60, 50, BufferedImage.TYPE_INT_RGB);
        bitmap.setRGB(30, 20, 0xffffff);
        ImageIO.write(bitmap, "png", withContent.toFile());
        var vision = mock(DocumentVisionClient.class);
        when(vision.capabilities()).thenReturn(Map.of("available", true));
        var blank = new DocumentStructureClient.Result(1000, 1000, List.of(), List.of());
        var figure = new DocumentStructureClient.Result(1000, 1000, List.of(
                new DocumentStructureClient.Block("figure", "", new double[]{100, 100, 900, 900},
                        null, 0, List.of(), "")), List.of());
        when(vision.recognizePage(any(), any())).thenReturn(blank, blank, figure);
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), null, vision);
        try (var service = closeable(ingestion)) {
            var falseBlank = ingestion.extractWithVision(withContent, "png", null, null);
            assertEquals("failed", falseBlank.status());
            assertEquals(0, falseBlank.completedPages());
            assertTrue(falseBlank.error().contains("图像仍有内容"));
            var actualBlank = ingestion.extractWithVision(image(), "png", null, null);
            assertEquals(1, actualBlank.completedPages());
            assertEquals("blank", actualBlank.pages().getFirst().method());
            var imageOnly = ingestion.extractWithVision(withContent, "png", null, null);
            assertEquals(0, imageOnly.completedPages());
            assertTrue(imageOnly.text().isEmpty());
            assertFalse(imageOnly.pages().getFirst().blocks().getFirst().indexed());
        }
    }

    @Test void mixedPdfProcessesEachPageAndUsesRotatedDisplayCoordinates() throws Exception {
        Path path = temp.resolve("mixed.pdf");
        try (PDDocument pdf = new PDDocument()) {
            PDPage digital = new PDPage(); pdf.addPage(digital);
            try (var content = new PDPageContentStream(pdf, digital)) {
                content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700); content.showText("Synthetic digital knowledge contains enough native characters."); content.endText();
            }
            PDPage scan = new PDPage(); scan.setRotation(90); pdf.addPage(scan);
            ByteArrayOutputStream bitmap = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "png", bitmap);
            try (var content = new PDPageContentStream(pdf, scan)) {
                content.drawImage(PDImageXObject.createFromByteArray(pdf, bitmap.toByteArray(), "synthetic"), 0, 0, 600, 700);
            }
            pdf.save(path.toFile());
        }
        byte[] before = Files.readAllBytes(path);
        var client = client(List.of(block("Synthetic scanned knowledge", 0.95)));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            var extraction = service.value.extract(path, "pdf");
            assertEquals("ok", extraction.status());
            assertEquals(2, extraction.report().processedPages());
            assertEquals(1, extraction.report().ocrPages());
            assertEquals("text", extraction.pages().getFirst().method());
            var scan = extraction.pages().get(1);
            assertEquals("ocr", scan.method());
            assertEquals(792, scan.width()); assertEquals(612, scan.height());
            assertEquals("pt", scan.coordinateUnit());
            assertTrue(extraction.text().contains("digital knowledge"));
            assertTrue(extraction.text().contains("scanned knowledge"));
            assertTrue(scan.blocks().getFirst().rect()[2] < 100);
            assertEquals(64, extraction.sourceSha256().length());
            assertArrayEquals(before, Files.readAllBytes(path));
            assertOffsets(extraction);
            verify(client, times(1)).recognize(any(), any());
        }
    }

    @Test void oversizedPdfScansFitBothOcrEnginesAndKeepRotatedCropCoordinatesOnResume() throws Exception {
        Path path = temp.resolve("synthetic-oversized.pdf");
        try (PDDocument pdf = new PDDocument()) {
            var scan = new PDPage(new PDRectangle(2600, 3300));
            scan.setCropBox(new PDRectangle(100, 150, 2400, 3000));
            scan.setRotation(90);
            pdf.addPage(scan);
            var pixels = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "png", pixels);
            try (var content = new PDPageContentStream(pdf, scan)) {
                content.drawImage(PDImageXObject.createFromByteArray(pdf, pixels.toByteArray(), "synthetic"), 100, 150, 2400, 3000);
            }
            pdf.save(path.toFile());
        }
        byte[] original = Files.readAllBytes(path);
        var basic = mock(DocumentOcrClient.class);
        when(basic.configured()).thenReturn(true);
        when(basic.recognize(any(), any())).thenAnswer(call -> {
            var size = assertAdaptiveRaster(call.getArgument(0));
            return new DocumentOcrClient.Result("tesseract", "synthetic", size[0], size[1],
                    List.of(new DocumentOcrClient.Block("b1", "para", "Synthetic adaptive OCR", centralRect(size), 0.96, 3)),
                    List.of());
        });
        var structure = mock(DocumentStructureClient.class);
        when(structure.configured()).thenReturn(true);
        when(structure.recognize(any(), any())).thenAnswer(call -> {
            var size = assertAdaptiveRaster(call.getArgument(0));
            return new DocumentStructureClient.Result(size[0], size[1], List.of(new DocumentStructureClient.Block(
                    "para", "Synthetic adaptive layout", centralRect(size), 0.96, 0, List.of(), null)), List.of());
        });
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), basic, structure))) {
            var plain = service.value.extract(path, "pdf", false, null, null);
            assertAdaptiveCoordinates(plain);
            var previous = new DocumentIngestionService.Extraction("empty", "", 0, null, plain.sourceSha256(),
                    plain.pipelineVersion(), List.of(new DocumentIngestionService.Page(1, 3000, 2400, "pt", "text", List.of())),
                    new DocumentIngestionService.QualityReport(1, 1, 0, 1, null,
                            List.of("第 1 页未进入索引：图像像素预算超限"), true, true));
            var structured = service.value.extract(path, "pdf", true, previous, null);
            assertAdaptiveCoordinates(structured);
            assertEquals(plain.sourceSha256(), structured.sourceSha256());
            assertFalse(structured.report().warnings().stream().anyMatch(warning -> warning.contains("图像像素预算超限")));
            assertArrayEquals(original, Files.readAllBytes(path));
            verify(basic, times(1)).recognize(any(), any());
            verify(structure, times(1)).recognize(any(), any());
        }
    }

    private static int[] assertAdaptiveRaster(byte[] png) {
        // PNG stores pixel dimensions in the IHDR chunk. Checking it avoids decoding another large bitmap in the test.
        var header = ByteBuffer.wrap(png, 16, 8);
        int width = header.getInt(), height = header.getInt();
        assertTrue((long) width * height <= 12_000_000);
        assertTrue(width > height);
        assertTrue(width >= 3800, "use the highest useful resolution within the budget");
        return new int[]{width, height};
    }

    private static double[] centralRect(int[] size) {
        return new double[]{size[0] / 4.0, size[1] / 5.0, size[0] * 0.75, size[1] * 0.8};
    }

    private static void assertAdaptiveCoordinates(DocumentIngestionService.Extraction extraction) {
        assertEquals("ok", extraction.status());
        assertFalse(extraction.report().partial());
        assertFalse(extraction.report().truncated());
        assertEquals(1, extraction.completedPages());
        var scan = extraction.pages().getFirst();
        assertEquals("ocr", scan.method());
        assertEquals("pt", scan.coordinateUnit());
        assertEquals(3000, scan.width());
        assertEquals(2400, scan.height());
        assertArrayEquals(new double[]{750, 480, 2250, 1920}, scan.blocks().getFirst().rect(), 0.001);
        assertTrue(extraction.report().warnings().stream().anyMatch(warning -> warning.contains("自适应渲染至")));
        assertOffsets(extraction);
    }

    @Test void pdfOverOldSizeLimitStillReachesTheExtractor() throws Exception {
        Path path = temp.resolve("large.pdf");
        try (PDDocument pdf = new PDDocument(IOUtils.createTempFileOnlyStreamCache())) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText("Synthetic knowledge in a large PDF.");
                content.endText();
            }
            var padding = new PDStream(pdf);
            pdf.getDocumentCatalog().getCOSObject().setItem(COSName.getPDFName("SyntheticPadding"), padding);
            try (var out = padding.createOutputStream()) {
                byte[] zeroes = new byte[1024 * 1024];
                for (int mib = 0; mib < 65; mib++) out.write(zeroes);
            }
            pdf.save(path.toFile());
        }
        assertTrue(Files.size(path) > 64L * 1024 * 1024);
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var extraction = service.value.extract(path, "pdf");
            assertEquals("ok", extraction.status());
            assertTrue(extraction.text().contains("Synthetic knowledge in a large PDF."));
            assertEquals(1, extraction.report().processedPages());
        }
    }

    @Test void qualityGateRetainsRawBlocksButOnlyIndexesAcceptedText() throws Exception {
        var client = client(List.of(block("  accepted first  ", 0.95), block("low confidence", 0.4),
                block("broken \uFFFD text", 0.99), block("accepted final", 0.9)));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            var extraction = service.value.extract(image(), "png");
            assertEquals("ok", extraction.status());
            assertEquals("accepted first\n\naccepted final", extraction.text());
            assertTrue(extraction.report().partial());
            var blocks = extraction.pages().getFirst().blocks();
            assertEquals("  accepted first  ", blocks.getFirst().rawText());
            assertEquals("low_confidence", blocks.get(1).quality());
            assertEquals("garbled", blocks.get(2).quality());
            assertEquals(-1, blocks.get(1).start());
            assertOffsets(extraction);
        }
    }

    @Test void noAcceptedOcrTextCannotBecomeSuccessful() throws Exception {
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client(List.of(block("unreliable", 0.1)))))) {
            var extraction = service.value.extract(image(), "png");
            assertEquals("empty", extraction.status());
            assertTrue(extraction.text().isEmpty());
            assertEquals(1, extraction.report().rejectedPages());
            assertTrue(extraction.report().partial());
        }
    }

    @Test void documentedOcrLimitNoticeDoesNotMarkACompleteRecognitionPartial() throws Exception {
        var client = mock(DocumentOcrClient.class); when(client.configured()).thenReturn(true);
        when(client.recognize(any(), any())).thenReturn(new DocumentOcrClient.Result("tesseract", "synthetic", 120, 80,
                List.of(block("Synthetic complete recognition", 0.95)),
                List.of("ocr_text_only: formulas and complex tables require manual verification")));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            var result = service.value.extract(image(), "png");
            assertEquals("ok", result.status()); assertFalse(result.report().partial());
            assertFalse(result.report().warnings().isEmpty());
        }
    }

    @Test void unavailableOcrAndTimeoutAreVisibleAndDoNotThrow() throws Exception {
        var disabled = new DocumentOcrClient(mock(OcrModelRouting.class));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), disabled))) {
            var extraction = service.value.extract(image(), "png");
            assertNotEquals("ok", extraction.status());
            assertTrue(extraction.report().warnings().stream()
                    .anyMatch(w -> w.contains("OCR 模型") && w.contains("选择档案")));
        }
        var slow = mock(DocumentOcrClient.class); when(slow.configured()).thenReturn(true);
        when(slow.recognize(any(), any())).thenAnswer(call -> { Thread.sleep(1000); throw new IllegalStateException("synthetic timeout"); });
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), slow, 50))) {
            long started = System.nanoTime();
            var extraction = service.value.extract(image(), "png");
            assertNotEquals("ok", extraction.status());
            assertTrue(extraction.report().truncated());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 700);
        }
    }

    @Test void preservesRestoredFormulaAndRejectsUncertainCandidate() throws Exception {
        Path path = temp.resolve("formula.pdf");
        try (PDDocument pdf = new PDDocument()) { pdf.addPage(new PDPage()); pdf.save(path.toFile()); }
        var layout = mock(PdfLayoutExtractor.class);
        when(layout.extractPage(any(), eq(1))).thenReturn(new PdfLayoutExtractor.PageLayout(1, 1, List.of(
                new PdfLayoutExtractor.Block("para", "Synthetic introductory paragraph has sufficient native text.", 0),
                new PdfLayoutExtractor.Block("formula", "a / b", 0, null, 1, new double[]{10, 10, 60, 30}, "\\frac{a}{b}", "restored", "synthetic"),
                new PdfLayoutExtractor.Block("formula", "uncertain symbols", 0, null, 1, null, "x^2", "partial", "check original"))));
        try (var service = closeable(new DocumentIngestionService(layout, new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var result = service.value.extract(path, "pdf");
            assertTrue(result.text().contains("$$\n\\frac{a}{b}\n$$"));
            assertFalse(result.text().contains("x^2"));
            assertEquals("uncertain_formula", result.pages().getFirst().blocks().get(2).quality());
            assertTrue(result.report().partial());
            verify(layout, times(1)).extractPage(any(), eq(1));
            assertOffsets(result);
        }
    }

    @Test void compatibilityEntryPointKeepsStandaloneParserAndDetailedDelegation() throws Exception {
        Path plain = temp.resolve("synthetic.txt"); Files.writeString(plain, "Synthetic text\r\n\r\n\r\ncleaned");
        var texts = new DocumentTextService();
        assertEquals("ok", texts.extract(plain, "txt", Files.size(plain)).status());
        assertEquals("unsupported", texts.extract(image(), "png", 100).status());
        var detailed = texts.extractDetailed(plain, "txt", Files.size(plain));
        assertEquals("Synthetic text\n\ncleaned", detailed.text());
        assertOffsets(detailed);
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client(List.of(block("Image text", 0.9)))))) {
            texts.setDocumentIngestionService(service.value);
            assertEquals("Image text", texts.extract(image(), "png", 100).text());
            assertEquals("ocr", texts.extractDetailed(image(), "png", 100).pages().getFirst().method());
        }
    }

    @Test void largeScanWithThirtyCharacterHeaderStillRequiresOcr() throws Exception {
        Path path = temp.resolve("header-scan.pdf");
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage(); pdf.addPage(page);
            ByteArrayOutputStream bitmap = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "png", bitmap);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.drawImage(PDImageXObject.createFromByteArray(pdf, bitmap.toByteArray(), "synthetic scan"), 0, 0, 612, 720);
                content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(20, 760); content.showText("Synthetic header thirty characters only"); content.endText();
            }
            pdf.save(path.toFile());
        }
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var result = service.value.extract(path, "pdf");
            assertNotEquals("ok", result.status());
            assertTrue(result.text().isEmpty());
            assertTrue(result.pages().getFirst().blocks().stream().anyMatch(b -> b.rawText().contains("Synthetic header")
                    && b.quality().equals("ocr_required") && !b.indexed()));
        }
        var client = client(List.of(block("Recognized scan body", 0.9)));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            var result = service.value.extract(path, "pdf");
            assertEquals("Recognized scan body", result.text());
            assertEquals(1, result.report().ocrPages());
        }
    }

    @Test void shortNativeOnlyPdfDoesNotRequireOcrOrLoseItsText() throws Exception {
        Path path = temp.resolve("short-native.pdf");
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage(); pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(20, 700); content.showText("Short native text."); content.endText();
            }
            pdf.save(path.toFile());
        }
        var client = mock(DocumentOcrClient.class);
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            var result = service.value.extract(path, "pdf");
            assertEquals("ok", result.status()); assertEquals("Short native text.", result.text());
            assertEquals(0, result.report().ocrPages()); assertFalse(result.report().partial());
            verifyNoInteractions(client);
        }
    }

    @Test void tiffResumesPastTheOcrCapAndRetriesRejectedPagesAfterMissingPages() throws Exception {
        Path path = temp.resolve("synthetic-multipage.tiff");
        var writer = ImageIO.getImageWritersByFormatName("TIFF").next();
        try (var output = ImageIO.createImageOutputStream(path.toFile())) {
            writer.setOutput(output); writer.prepareWriteSequence(null);
            for (int i = 0; i < 21; i++) writer.writeToSequence(
                    new IIOImage(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), null, null), null);
            writer.endWriteSequence();
        } finally { writer.dispose(); }
        var client = mock(DocumentOcrClient.class);
        var calls = new AtomicInteger();
        when(client.configured()).thenReturn(true);
        when(client.recognize(any(), any())).thenAnswer(call -> {
            int number = calls.incrementAndGet();
            var diagnostics = number == 2 ? IntStream.range(0, 205)
                    .mapToObj(index -> "ocr_text_only: synthetic advisory " + index).toList() : List.<String>of();
            return new DocumentOcrClient.Result("tesseract", "synthetic", 120, 80,
                    List.of(block("Synthetic TIFF OCR attempt " + number, number == 1 ? 0.2 : 0.9)), diagnostics);
        });
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), client))) {
            List<DocumentIngestionService.Progress> progress = new ArrayList<>();
            var result = service.value.extract(path, "tiff", false, null, progress::add);
            assertEquals("ok", result.status());
            assertEquals(21, result.report().totalPages());
            assertEquals(20, result.report().processedPages());
            assertEquals(19, result.completedPages());
            assertEquals(20, result.report().ocrPages());
            assertTrue(result.report().partial()); assertTrue(result.report().truncated());
            assertTrue(result.report().warnings().stream().anyMatch(w -> w.contains("20 页")));
            assertEquals(200, result.report().warnings().size());
            assertEquals(new DocumentIngestionService.Progress("extracting", 19, 21, 20), progress.getLast());

            progress.clear();
            var resumed = service.value.extract(path, "tiff", false, result, progress::add);
            assertEquals(21, resumed.report().processedPages());
            assertEquals(21, resumed.completedPages());
            assertEquals(21, resumed.report().ocrPages());
            assertEquals(List.of(21, 1), progress.stream().map(DocumentIngestionService.Progress::currentPage)
                    .filter(page -> page > 0).distinct().toList());
            assertEquals(new DocumentIngestionService.Progress("extracting", 19, 21, 0), progress.get(1));
            assertEquals(new DocumentIngestionService.Progress("extracting", 21, 21, 1), progress.getLast());
            assertTrue(resumed.text().startsWith("Synthetic TIFF OCR attempt 22\n\nSynthetic TIFF OCR attempt 2"));
            assertTrue(resumed.text().endsWith("Synthetic TIFF OCR attempt 21"));
            assertEquals(21, resumed.pages().getLast().page());
            assertFalse(resumed.report().partial()); assertFalse(resumed.report().truncated());
            assertFalse(resumed.report().warnings().stream().anyMatch(w -> w.contains("20 页") || w.contains("low_confidence")));
            assertOffsets(resumed);
            verify(client, times(22)).recognize(any(), any());
        }
    }

    @Test void changedSourceNeverReusesEarlierIndexedText() throws Exception {
        Path path = image();
        var ocr = client(List.of(block("Prior document text", 0.9)));
        try (var service = closeable(new DocumentIngestionService(new PdfLayoutExtractor(), ocr))) {
            var previous = service.value.extract(path, "png");
            BufferedImage replacement = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
            replacement.setRGB(0, 0, 0xFFFFFF);
            ImageIO.write(replacement, "png", path.toFile());
            doReturn(new DocumentOcrClient.Result("tesseract", "synthetic", 120, 80,
                    List.of(block("Current document text", 0.9)), List.of())).when(ocr).recognize(any(), any());
            var result = service.value.extract(path, "png", false, previous, null);
            assertNotEquals(previous.sourceSha256(), result.sourceSha256());
            assertEquals("Current document text", result.text());
            verify(ocr, times(2)).recognize(any(), any());
        }
    }

    @Test void resumeKeepsPriorAcceptedBlocksWhenAdditionalPagesRevealRepeatedHeaders() throws Exception {
        Path path = temp.resolve("margins.pdf");
        try (PDDocument pdf = new PDDocument()) {
            for (int i = 0; i < 3; i++) pdf.addPage(new PDPage());
            pdf.save(path.toFile());
        }
        var layout = mock(PdfLayoutExtractor.class);
        when(layout.extractPage(any(), anyInt())).thenAnswer(call -> nativePage(call.getArgument(1)));
        when(layout.extractPage(any(), eq(3))).thenThrow(new IllegalStateException("synthetic unavailable page"))
                .thenReturn(nativePage(3));
        try (var service = closeable(new DocumentIngestionService(layout, new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var previous = service.value.extract(path, "pdf");
            assertEquals(2, previous.completedPages());
            var resumed = service.value.extract(path, "pdf", false, previous, null);
            assertEquals(3, resumed.completedPages());
            for (int i = 0; i < 2; i++) {
                var original = previous.pages().get(i).blocks().getFirst();
                var retained = resumed.pages().get(i).blocks().getFirst();
                assertEquals(original, retained);
                assertTrue(retained.indexed());
            }
            assertEquals("page_furniture", resumed.pages().getLast().blocks().getFirst().quality());
            assertFalse(resumed.report().partial());
            assertOffsets(resumed);
            verify(layout, times(1)).extractPage(any(), eq(1));
            verify(layout, times(1)).extractPage(any(), eq(2));
            verify(layout, times(2)).extractPage(any(), eq(3));
        }
    }

    @Test void emptyPdfPageIsCompleteWithoutAnOcrAttempt() throws Exception {
        Path path = temp.resolve("with-blank.pdf");
        try (PDDocument pdf = new PDDocument()) {
            pdf.addPage(new PDPage());
            pdf.addPage(new PDPage());
            pdf.save(path.toFile());
        }
        var layout = mock(PdfLayoutExtractor.class);
        when(layout.extractPage(any(), eq(1))).thenReturn(new PdfLayoutExtractor.PageLayout(1, 1, List.of()));
        when(layout.extractPage(any(), eq(2))).thenReturn(nativePage(2));
        var ocr = mock(DocumentOcrClient.class);
        try (var service = closeable(new DocumentIngestionService(layout, ocr))) {
            var result = service.value.extract(path, "pdf");
            assertEquals("blank", result.pages().getFirst().method());
            assertEquals(2, result.completedPages());
            assertEquals(0, result.report().rejectedPages());
            assertFalse(result.report().partial());
            verifyNoInteractions(ocr);
        }
    }

    private static PdfLayoutExtractor.PageLayout nativePage(int number) {
        return new PdfLayoutExtractor.PageLayout(number, 1, List.of(
                new PdfLayoutExtractor.Block("para", "Repeated margin text", 0, null, number,
                        new double[]{10, 10, 100, 20}, null, null, null),
                new PdfLayoutExtractor.Block("para", "Original body on page " + number, 0, null, number,
                        new double[]{30, 200, 400, 230}, null, null, null)));
    }

    @Test void formerAggregateBlockAndCharacterLimitsDoNotStopCleaning() throws Exception {
        Path path = temp.resolve("long-native.pdf");
        try (PDDocument pdf = new PDDocument()) { pdf.addPage(new PDPage()); pdf.save(path.toFile()); }
        var layout = mock(PdfLayoutExtractor.class);
        String first = "a".repeat(800_000 - 20);
        String tail = "Whole tail paragraph";
        var nativeBlocks = new ArrayList<PdfLayoutExtractor.Block>();
        nativeBlocks.add(new PdfLayoutExtractor.Block("para", first, 0));
        nativeBlocks.addAll(java.util.Collections.nCopies(20_000, new PdfLayoutExtractor.Block("para", tail, 0)));
        when(layout.extractPage(any(), eq(1))).thenReturn(new PdfLayoutExtractor.PageLayout(1, 1, nativeBlocks));
        try (var service = closeable(new DocumentIngestionService(layout, new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var result = service.value.extract(path, "pdf");
            assertEquals(first + ("\n\n" + tail).repeat(20_000), result.text());
            assertEquals(20_001, result.pages().getFirst().blocks().size());
            assertEquals(1, result.completedPages());
            assertFalse(result.report().truncated());
            assertFalse(result.report().partial());
            assertTrue(result.limitReasons().isEmpty());
            assertOffsets(result);
        }
        Path markdown = temp.resolve("existing.md"); String original = "Symbols only: \uE000";
        Files.writeString(markdown, original);
        var legacy = new DocumentTextService().extractDetailed(markdown, "md", Files.size(markdown));
        assertEquals("ok", legacy.status()); assertEquals(original, legacy.text());
    }

    @Test void nativePdfProcessesPagesPastTheFormerPageLimit() throws Exception {
        Path path = temp.resolve("synthetic-501-pages.pdf");
        try (PDDocument pdf = new PDDocument()) {
            for (int i = 0; i < 501; i++) pdf.addPage(new PDPage());
            pdf.save(path.toFile());
        }
        var layout = mock(PdfLayoutExtractor.class);
        when(layout.extractPage(any(), anyInt())).thenAnswer(call -> new PdfLayoutExtractor.PageLayout(call.getArgument(1), 1,
                List.of(new PdfLayoutExtractor.Block("para", "Synthetic bounded native page content", 0))));
        try (var service = closeable(new DocumentIngestionService(layout, new DocumentOcrClient(mock(OcrModelRouting.class))))) {
            var result = service.value.extract(path, "pdf");
            assertEquals(501, result.report().totalPages()); assertEquals(501, result.report().processedPages());
            assertEquals(501, result.completedPages());
            assertEquals(501, result.pages().getLast().page());
            assertFalse(result.report().partial()); assertFalse(result.report().truncated());
            verify(layout, times(501)).extractPage(any(), anyInt());
        }
    }

    private static void assertOffsets(DocumentIngestionService.Extraction extraction) {
        for (var page : extraction.pages()) for (var block : page.blocks()) {
            if (block.indexed()) {
                String expected="markdown".equals(extraction.format())
                        ? DocumentMarkdownWriter.projectForIndex(block.markdown()) : block.cleanText();
                assertEquals(expected, extraction.text().substring(block.start(), block.end()));
                if ("markdown".equals(extraction.format())) assertEquals(block.markdown(),
                        extraction.markdown().substring(block.markdownStart(),block.markdownEnd()));
            }
            else { assertEquals(-1, block.start()); assertEquals(-1, block.end()); }
        }
        assertEquals(extraction.text().length(), extraction.chars());
    }
    private static ServiceHandle closeable(DocumentIngestionService value) { return new ServiceHandle(value); }
    private record ServiceHandle(DocumentIngestionService value) implements AutoCloseable {
        public void close() { value.close(); }
    }
}
