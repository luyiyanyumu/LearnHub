package org.dyh.learnhub.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentPauseIntegrationTest {
    private static final long FILE_ID = 8L;
    private static final String KIND = "extraction";
    @TempDir Path work;

    @Test void pausesAtTheCurrentPageAndResumesFromDiskWithTheSameJobId() throws Exception {
        String previousDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        var pageTwo = new CountDownLatch(1);
        var finishPageTwo = new CountDownLatch(1);
        var structure = mock(DocumentStructureClient.class);
        when(structure.configured()).thenReturn(true);
        var calls = new AtomicInteger();
        when(structure.recognize(any(byte[].class), any(Duration.class))).thenAnswer(unused -> {
            int page = calls.incrementAndGet();
            if (page == 2) {
                pageTwo.countDown();
                if (!finishPageTwo.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Synthetic page timed out");
            }
            String text = "Synthetic scan of page " + page;
            var pixels = ImageIO.read(new ByteArrayInputStream(unused.getArgument(0, byte[].class)));
            return new DocumentStructureClient.Result(pixels.getWidth(), pixels.getHeight(),
                    List.of(new DocumentStructureClient.Block("para", text,
                            new double[]{10, 10, pixels.getWidth() - 10, 45}, .98, 0, List.of(), "")), List.of());
        });
        var layout = new PdfLayoutExtractor();
        var ingestion = new DocumentIngestionService(layout, mock(DocumentOcrClient.class), structure);
        DocumentProcessingJobs jobs = null;
        try {
            Path source = Files.createDirectories(work.resolve("uploads")).resolve("pause-synthetic.pdf");
            writeSource(source);
            String revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));

            var text = new DocumentTextService();
            text.setDocumentIngestionService(ingestion);
            var mapper = mock(FileInfoMapper.class);
            var vectors = mock(VectorIndexService.class);
            var formulaJobs = mock(DocumentBlockRecognitionJobs.class);
            when(vectors.reindexChanged()).thenReturn(Map.of("configured", false));
            var file = new FileInfo();
            file.setId(FILE_ID);
            file.setOriginName(source.getFileName().toString());
            file.setStoreName(source.getFileName().toString());
            file.setExt("pdf");
            file.setSize(Files.size(source));
            var published = published(revision);
            file.setTextStatus("ok");
            file.setTextContent(published.text());
            file.setTextChars(published.chars());
            when(mapper.selectById(FILE_ID)).thenReturn(file);
            var store = new DocumentExtractionStore();
            store.save(FILE_ID, source, published);
            jobs = new DocumentProcessingJobs(storage(mapper, text, layout), vectors, formulaJobs);

            String id = (String) jobs.startCleaning(FILE_ID, false, false, FileStorageService.CleaningMethod.OCR).get("id");
            assertTrue(pageTwo.await(5, TimeUnit.SECONDS), "OCR did not reach the second page");
            assertEquals("pausing", jobs.pause(id, KIND).get("status"));
            finishPageTwo.countDown();
            var paused = waitFor(jobs, id, "paused");
            assertEquals(2, calls.get());
            assertEquals(2, ((Map<?, ?>) paused.get("pageProgress")).get("completedPages"));
            assertEquals(published.text(), file.getTextContent());
            verifyNoInteractions(vectors, formulaJobs);

            jobs.close();
            jobs = new DocumentProcessingJobs(storage(mapper, text, layout), vectors, formulaJobs);
            assertEquals("paused", jobs.status(id, KIND).get("status"));
            assertEquals(id, jobs.resume(id, KIND).get("id"));
            var complete = waitFor(jobs, id, "partial");
            assertEquals(true, complete.get("pendingUpgrade"));
            assertEquals(5, calls.get(), "a completed page was recognized again");
            var candidate = store.readPendingScan(FILE_ID, source).orElseThrow();
            assertEquals(5, candidate.completedPages());
            assertEquals(List.of(1, 2, 3, 4, 5), candidate.pages().stream().map(Page::page).toList());
            assertEquals(published.text(), file.getTextContent());
            verifyNoInteractions(vectors);
        } finally {
            finishPageTwo.countDown();
            if (jobs != null) jobs.close();
            ingestion.close();
            System.setProperty("user.dir", previousDirectory);
        }
    }

    @Test void restoresDeepSeekRetryCountWhenTheSameJobResumesFromDisk() throws Exception {
        String previousDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        var firstRetry = new CountDownLatch(1);
        var finishFirstRetry = new CountDownLatch(1);
        var secondRetry = new CountDownLatch(1);
        var finishSecondRetry = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        String region = "<｜ref｜>text<｜/ref｜><｜box｜>[[100,200,700,800]]<｜/box｜>\n";
        when(cloud.recognize(any(Path.class), eq("pdf"), any(Duration.class))).thenAnswer(call -> {
            int attempt = calls.incrementAndGet();
            try (var pdf = Loader.loadPDF(call.getArgument(0, Path.class).toFile())) {
                if (attempt == 1) {
                    assertEquals(5, pdf.getNumberOfPages());
                    return new DocumentDeepSeekOcrClient.Result(IntStream.range(0, 5)
                            .mapToObj(index -> new DocumentDeepSeekOcrClient.Page(index,
                                    index == 1 ? "" : region + "Synthetic scan of page " + (index + 1), "stop"))
                            .toList());
                }
                assertEquals(1, pdf.getNumberOfPages());
                assertEquals(121f, pdf.getPage(0).getMediaBox().getWidth());
            }
            if (attempt == 2) {
                firstRetry.countDown();
                assertTrue(finishFirstRetry.await(5, TimeUnit.SECONDS));
                return new DocumentDeepSeekOcrClient.Result(List.of(new DocumentDeepSeekOcrClient.Page(0, "", "stop")));
            }
            assertEquals(3, attempt);
            secondRetry.countDown();
            assertTrue(finishSecondRetry.await(5, TimeUnit.SECONDS));
            return new DocumentDeepSeekOcrClient.Result(List.of(
                    new DocumentDeepSeekOcrClient.Page(0, region + "Recovered synthetic page 2", "stop")));
        });
        var layout = new PdfLayoutExtractor();
        var ingestion = new DocumentIngestionService(layout, mock(DocumentOcrClient.class), null, null, cloud);
        DocumentProcessingJobs jobs = null;
        try {
            Path source = Files.createDirectories(work.resolve("uploads")).resolve("pause-deepseek-synthetic.pdf");
            writeSource(source);
            var text = new DocumentTextService();
            text.setDocumentIngestionService(ingestion);
            var mapper = mock(FileInfoMapper.class);
            var vectors = mock(VectorIndexService.class);
            var formulaJobs = mock(DocumentBlockRecognitionJobs.class);
            var file = new FileInfo();
            file.setId(FILE_ID);
            file.setOriginName(source.getFileName().toString());
            file.setStoreName(source.getFileName().toString());
            file.setExt("pdf");
            file.setSize(Files.size(source));
            when(mapper.selectById(FILE_ID)).thenReturn(file);
            jobs = new DocumentProcessingJobs(storage(mapper, text, layout), vectors, formulaJobs);

            String id = (String) jobs.startCleaning(FILE_ID, false, false, FileStorageService.CleaningMethod.DEEPSEEK_OCR).get("id");
            assertTrue(firstRetry.await(5, TimeUnit.SECONDS), "first automatic retry did not reach OCR");
            assertEquals("正在重试第 2 页（1/3）", jobs.status(id, KIND).get("stage"));
            assertEquals("pausing", jobs.pause(id, KIND).get("status"));
            finishFirstRetry.countDown();
            waitFor(jobs, id, "paused");
            assertEquals(2, calls.get());
            verifyNoInteractions(formulaJobs);

            jobs.close();
            jobs = new DocumentProcessingJobs(storage(mapper, text, layout), vectors, formulaJobs);
            assertEquals(id, jobs.resume(id, KIND).get("id"));
            assertTrue(secondRetry.await(5, TimeUnit.SECONDS), "second automatic retry did not reach OCR");
            assertEquals("正在重试第 2 页（2/3）", jobs.status(id, KIND).get("stage"));
            finishSecondRetry.countDown();
            assertEquals(true, waitFor(jobs, id, "partial").get("pendingUpgrade"));
            assertEquals(3, calls.get());
            var candidate = new DocumentExtractionStore().readPendingScan(FILE_ID, source).orElseThrow();
            assertEquals(5, candidate.completedPages());
            assertTrue(candidate.text().contains("Recovered synthetic page 2"));
            verifyNoInteractions(vectors);
        } finally {
            finishFirstRetry.countDown();
            finishSecondRetry.countDown();
            if (jobs != null) jobs.close();
            ingestion.close();
            System.setProperty("user.dir", previousDirectory);
        }
    }

    private static FileStorageService storage(FileInfoMapper mapper, DocumentTextService text, PdfLayoutExtractor layout) {
        return new FileStorageService(mapper, null, text, layout, null, null,
                mock(ApplicationEventPublisher.class), null, null, null);
    }

    private static Map<String, Object> waitFor(DocumentProcessingJobs jobs, String id, String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        Map<String, Object> result;
        do {
            result = jobs.status(id, KIND);
            if (status.equals(result.get("status"))) return result;
            if (List.of("failed", "partial", "completed").contains(result.get("status"))) break;
            TimeUnit.MILLISECONDS.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected " + status + " but got " + result);
    }

    private static void writeSource(Path source) throws Exception {
        try (var pdf = new PDDocument()) {
            for (int index = 0; index < 5; index++) {
                var page = new PDPage(new PDRectangle(120 + index, 160));
                pdf.addPage(page);
                try (var content = new PDPageContentStream(pdf, page)) {
                    content.addRect(12, 100, 60 + index, 8);
                    content.fill();
                }
            }
            pdf.save(source.toFile());
        }
    }

    private static Extraction published(String revision) {
        String body = "Synthetic previously published passage";
        var block = new Block("published", "para", body, body, 1, new double[]{10, 10, 110, 45},
                120, 160, .98, "accepted", true, -1, -1);
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, revision, PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "text", List.of(block))),
                new QualityReport(5, 1, 0, 0, .98, List.of(), false, true)));
    }
}
