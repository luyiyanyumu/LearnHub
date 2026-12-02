package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentDecorativeIngestionTest {
    private static final long FILE_ID = 93L;
    private static final double[] FIGURE_RECT = {20, 40, 100, 90};

    @TempDir Path directory;
    private String previousDirectory;
    private Path source;
    private byte[] original;
    private String revision;
    private FileInfo info;
    private DocumentMediaAssets.Asset figure;
    private DocumentTextService parser;
    private DocumentDecorativeFigureClient classifier;
    private DocumentExtractionStore store;
    private FileStorageService files;

    @BeforeEach void setup() throws Exception {
        previousDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", directory.toString());
        source = Files.createDirectories(directory.resolve("uploads")).resolve("synthetic.pdf");
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            document.addPage(page);
            try (var drawing = new PDPageContentStream(document, page)) {
                drawing.setNonStrokingColor(Color.GRAY);
                drawing.addRect(48, 87, 17, 8);
                drawing.fill();
            }
            document.save(source.toFile());
            figure = new DocumentMediaAssets(FILE_ID, source).pdf(document, 1, FIGURE_RECT);
        }
        original = Files.readAllBytes(source);
        revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
        info = new FileInfo();
        info.setId(FILE_ID);
        info.setStoreName(source.getFileName().toString());
        info.setOriginName("Synthetic scan");
        info.setExt("pdf");
        info.setSize((long) original.length);
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(FILE_ID)).thenReturn(info);
        parser = mock(DocumentTextService.class);
        classifier = mock(DocumentDecorativeFigureClient.class);
        when(parser.extractDetailed(source, "pdf", info.getSize())).thenReturn(extraction(figure.src()));
        store = new DocumentExtractionStore();
        files = new FileStorageService(mapper, null, parser, null, null, null,
                mock(ApplicationEventPublisher.class), null, null, null);
        files.setExtractionStore(store);
        files.setDecorativeFigureClient(classifier);
    }

    @AfterEach void restoreDirectory() {
        System.setProperty("user.dir", previousDirectory);
    }

    @Test void reextractionPreservesTheOriginalFigureAndKeepsUnrelatedContentForReview() throws Exception {
        files.reextract(FILE_ID, false);

        var saved = published();
        var decoration = block(saved, "p1-drawing-text");
        assertEquals(DocumentDecorativeReview.ORIGINAL_IMAGE_FRAGMENT, decoration.quality());
        assertEquals("5S", decoration.rawText());
        assertFalse(decoration.indexed());
        assertEquals(-1, decoration.markdownStart());
        assertFalse(saved.markdown().contains("5S"));

        var drawing = block(saved, "p1-drawing");
        assertEquals(figure.src(), drawing.src());
        assertEquals(drawing.markdown(), saved.markdown().substring(drawing.markdownStart(), drawing.markdownEnd()));
        assertEquals(List.of(figure.src()), store.assets(FILE_ID, source, saved).stream()
                .map(DocumentExtractionStore.Asset::name).toList());
        assertArrayEquals(original, Files.readAllBytes(source));

        var unclear = block(saved, "p1-learning-objective");
        assertEquals("low_confidence", unclear.quality());
        assertEquals(unclear.cleanText(), saved.markdown().substring(unclear.markdownStart(), unclear.markdownEnd()));
        assertEquals("Synthetic indexed body", saved.text());
        assertEquals(1L, ((Map<?, ?>) files.markdownOf(FILE_ID).get("reviewSummary")).get("total"));
        verify(classifier).configured();
        verifyNoMoreInteractions(classifier);
    }

    @Test void savedFigureCleanupUpdatesOnlyThePinnedVersionWithoutTextExtraction() throws Exception {
        var originalReport = DocumentMarkdownWriter.render(extraction(figure.src()));
        info.setTextContent(originalReport.text());
        info.setTextStatus("ok");
        store.save(FILE_ID, source, originalReport);
        store.savePendingScan(FILE_ID, source, originalReport);
        String originalRevision = store.artifactRevision(published());

        var edited = files.retainOriginalFigures(FILE_ID,
                new FileStorageService.OriginalFigureRetention("published", revision, originalRevision));
        var saved = published();
        assertEquals(1, edited.get("foldedFragments"));
        assertEquals(0, edited.get("restoredImages"));
        assertEquals(originalReport.text(), saved.text());
        assertEquals(originalReport.markdown(), store.readPendingScan(FILE_ID, source).orElseThrow().markdown());
        assertEquals(DocumentDecorativeReview.ORIGINAL_IMAGE_FRAGMENT, block(saved, "p1-drawing-text").quality());
        assertEquals("low_confidence", block(saved, "p1-learning-objective").quality());
        assertTrue(saved.markdown().contains(figure.src()));
        assertThrows(IllegalStateException.class, () -> files.retainOriginalFigures(FILE_ID,
                new FileStorageService.OriginalFigureRetention("published", revision, originalRevision)));
        var repeated = files.retainOriginalFigures(FILE_ID,
                new FileStorageService.OriginalFigureRetention("published", revision, (String) edited.get("artifactRevision")));
        assertEquals(edited.get("artifactRevision"), repeated.get("artifactRevision"));
        assertEquals(0, repeated.get("foldedFragments"));
        verifyNoInteractions(classifier, parser);
    }

    @Test void newCleaningResolvesAContainedDigitOnlyAfterTheVerifiedOriginalIsClassifiedAsAWordCloud() {
        when(parser.extractDetailed(source, "pdf", info.getSize())).thenReturn(extraction(figure.src(), "5"));
        when(classifier.configured()).thenReturn(true);
        when(classifier.classify(any(byte[].class), any(Duration.class)))
                .thenReturn("{\"role\":\"decoration\",\"kind\":\"word_cloud\",\"certainty\":\"high\",\"hasMeaningfulContent\":false}");

        files.reextract(FILE_ID, false);

        var saved = published();
        assertEquals(DocumentDecorativeReview.QUALITY, block(saved, "p1-drawing-text").quality());
        assertEquals("low_confidence", block(saved, "p1-learning-objective").quality());
        assertEquals("Synthetic indexed body", saved.text());
        verify(classifier).classify(argThat(bytes -> java.util.Arrays.equals(bytes, figure.png())), any(Duration.class));
    }

    private Extraction extraction(String image) {
        return extraction(image, "5S");
    }

    private Extraction extraction(String image, String ocrGlyph) {
        var drawing = new Block("p1-drawing", "figure", "", "", 1, FIGURE_RECT, 120, 160,
                null, "non_text", false, -1, -1, 0, image, null, null, null);
        var fragment = new Block("p1-drawing-text", "para", ocrGlyph, ocrGlyph, 1, new double[]{45, 60, 66, 74}, 120, 160,
                .35, "low_confidence", false, -1, -1);
        String objective = "Synthetic learning objective";
        var unclear = new Block("p1-learning-objective", "para", objective, objective, 1,
                new double[]{15, 95, 105, 110}, 120, 160, .45, "low_confidence", false, -1, -1);
        String body = "Synthetic indexed body";
        var prose = new Block("p1-body", "para", body, body, 1, new double[]{15, 115, 105, 145}, 120, 160,
                .99, "accepted", true, -1, -1);
        return new Extraction("ok", "", 0, null, revision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", List.of(drawing, fragment, unclear, prose))),
                new QualityReport(1, 1, 1, 0, .99, List.of(), false, false));
    }

    private Extraction published() {
        return store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
    }

    private static Block block(Extraction extraction, String id) {
        return extraction.pages().getFirst().blocks().stream().filter(block -> id.equals(block.id())).findFirst().orElseThrow();
    }
}
