package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.common.KnowledgeChangedEvent;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentBlockRecognitionTest {
    private final DocumentOcrClient ocr = mock(DocumentOcrClient.class);
    private final DocumentDeepSeekOcrClient deepSeek = mock(DocumentDeepSeekOcrClient.class);
    private final DocumentVisionClient vision = mock(DocumentVisionClient.class);
    private final DocumentBlockRecognition recognition = new DocumentBlockRecognition(ocr, deepSeek, vision);

    @Test void bulkPlanScansPastTheVisiblePageAndKeepsUnchangedDraftIdentities(@TempDir Path work) throws Exception {
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("batch.pdf");
        try (var pdf = new PDDocument()) {
            pdf.addPage(new PDPage(new PDRectangle(120, 160)));
            pdf.save(source.toFile());
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var blocks = new ArrayList<Block>();
        for (int index = 1; index <= 23; index++)
            blocks.add(batchBlock("block-" + index, "low_confidence", new double[]{15, 40, 35, 60}));
        blocks.add(batchBlock("missing-crop", "low_confidence", null));
        blocks.add(batchBlock("duplicate", "low_confidence", new double[]{15, 40, 35, 60}));
        blocks.add(batchBlock("duplicate", "low_confidence", new double[]{16, 40, 35, 60}));
        blocks.add(batchBlock("coverage", "ocr_required", new double[]{15, 40, 35, 60}));

        var store = new DocumentExtractionStore();
        var published = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", List.of(pendingBlock()))),
                new QualityReport(1, 1, 1, 0, .8, List.of(), false, true)));
        var candidate = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", blocks)),
                new QualityReport(1, 1, 1, 0, .8, List.of(), false, true)));
        long id = 19L;
        store.save(id, source, published);
        store.savePendingScan(id, source, candidate);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextContent(published.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var files = new FileStorageService(mapper, null, null, null, null, null, null, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(candidate);
        try {
            var plan = files.planBlockRecognition(id, "candidate", sourceRevision, revision);
            assertEquals(23, plan.targets().size());
            assertEquals(4, plan.skipped());
            var last = plan.targets().getLast();
            assertEquals(new FileStorageService.BlockRecognitionRef(1, "block-23"), last.block());
            var missing = new FileStorageService.BlockRecognitionRef(1, "missing-crop");
            var duplicate = new FileStorageService.BlockRecognitionRef(1, "duplicate");
            var selected = files.planSelectedBlockRecognition(id, "candidate", sourceRevision, revision,
                    java.util.Set.of(plan.targets().getFirst().block(), last.block(), missing));
            assertEquals(List.of(plan.targets().getFirst(), last), selected.targets());
            assertEquals(1, selected.skipped());
            assertThrows(IllegalArgumentException.class, () -> files.planSelectedBlockRecognition(id, "candidate",
                    sourceRevision, revision, java.util.Set.of(duplicate)));
            assertEquals(Map.of(last.block(), last.fingerprint()), files.blockRecognitionFingerprints(id, "candidate",
                    sourceRevision, revision, List.of(last.block(), missing, duplicate)));
            assertThrows(IllegalArgumentException.class, () -> files.blockRecognitionFingerprints(id, "candidate",
                    sourceRevision, revision, plan.targets().stream().map(FileStorageService.BlockRecognitionTarget::block).toList()));
            assertEquals(1, files.planBlockRecognition(id, "published", sourceRevision, store.artifactRevision(published)).targets().size());

            var confirmed = files.reviewExtractionBlock(id, new FileStorageService.BlockReview("candidate", sourceRevision, revision,
                    1, "block-1", "confirm", "Longer text for the first review block", "text", null));
            String newRevision = (String) confirmed.get("artifactRevision");
            assertNotEquals(revision, newRevision);
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,
                    () -> files.checkBlockRecognitionRevision(id, "candidate", sourceRevision, revision));
            assertEquals(Map.of(last.block(), last.fingerprint()), files.blockRecognitionFingerprints(id, "candidate",
                    sourceRevision, newRevision, List.of(plan.targets().getFirst().block(), last.block())));
            assertEquals(store.artifactRevision(published), store.artifactRevision(store.read(id, source, published.text()).orElseThrow()));
            verifyNoInteractions(ocr, deepSeek, vision);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    private static Block batchBlock(String id, String quality, double[] rect) {
        return new Block(id, "para", "Old draft text", "Old draft text", 1, rect,
                120, 160, .4, quality, false, -1, -1);
    }

    @Test void batchFormulaAgreementCommitsOnlyValidIdenticalFormulaResultsToThePinnedVersion(@TempDir Path work) throws Exception {
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("formulas.pdf");
        try (var pdf = new PDDocument()) {
            pdf.addPage(new PDPage(new PDRectangle(120, 160)));
            pdf.save(source.toFile());
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var store = new DocumentExtractionStore();
        var text = new Block("indexed", "para", "Verified synthetic material", "Verified synthetic material", 1,
                new double[]{10, 10, 60, 20}, 120, 160, .99, "accepted", true, -1, -1);
        var published = formulaReport(sourceRevision, List.of(text, batchFormula("published-first", "s=5"),
                batchFormula("published-second", "t=6")));
        var candidate = formulaReport(sourceRevision, List.of(text,
                batchFormula("agree", "x^2+\r\n1"), batchFormula("other", "x^2+2"), batchFormula("space", "x + 1"),
                batchFormula("broken", "x_{"), batchFormula("uncertain", "x+\\text{?}"), batchFormula("text-match", "z=7"),
                batchFormula("wrong-fingerprint", "z=8"), batchBlock("prose", "low_confidence", new double[]{15, 40, 35, 60})));
        long id = 21L;
        store.save(id, source, published);
        store.savePendingScan(id, source, candidate);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextStatus("ok");
        info.setTextContent(published.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var events = mock(ApplicationEventPublisher.class);
        var files = new FileStorageService(mapper, null, null, null, null, null, events, null, null, null);
        files.setExtractionStore(store);

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String publishedRevision = store.artifactRevision(published), candidateRevision = store.artifactRevision(candidate);
        try {
            var plan = files.planBlockRecognition(id, "candidate", sourceRevision, candidateRevision);
            Map<FileStorageService.BlockRecognitionTarget, DocumentBlockRecognition.Preview> previews = new LinkedHashMap<>();
            for (var target : plan.targets()) {
                var preview = switch (target.block().blockId()) {
                    case "agree" -> recognizedFormula("  x^2+\n1  ");
                    case "other" -> recognizedFormula("x^2-2");
                    case "space" -> recognizedFormula("x+1");
                    case "broken" -> recognizedFormula("x_{");
                    case "uncertain" -> recognizedFormula("x+\\text{?}");
                    case "text-match" -> new DocumentBlockRecognition.Preview("z=7", "text", "ocr");
                    case "wrong-fingerprint" -> recognizedFormula("z=8");
                    case "prose" -> recognizedFormula("Old draft text");
                    default -> throw new AssertionError(target.block());
                };
                var identity = "wrong-fingerprint".equals(target.block().blockId())
                        ? new FileStorageService.BlockRecognitionTarget(target.block(), "different-identity") : target;
                previews.put(identity, preview);
            }

            var saved = files.confirmMatchingBlockFormulas(id, "candidate", sourceRevision, candidateRevision, previews);
            assertEquals(1, saved.confirmed());
            assertNotEquals(candidateRevision, saved.artifactRevision());
            var result = store.readPendingScan(id, source).orElseThrow();
            assertEquals(saved.artifactRevision(), store.artifactRevision(result));
            var agreed = result.pages().getFirst().blocks().get(1);
            assertTrue(agreed.indexed());
            assertEquals("x^2+\n1", agreed.latex());
            assertEquals("recognized", agreed.latexStatus());
            assertEquals(DocumentBlockReview.FORMULA_AGREEMENT, agreed.latexMessage());
            assertTrue(DocumentBlockReview.isResolved(agreed));
            assertFalse(DocumentBlockReview.hasManualDecision(agreed));
            assertTrue(result.pages().getFirst().blocks().stream().skip(2).noneMatch(Block::indexed));
            assertEquals(candidate.completedPages(), result.completedPages());
            var other = plan.targets().stream().filter(target -> "other".equals(target.block().blockId())).findFirst().orElseThrow();
            assertEquals(Map.of(other.block(), other.fingerprint()), files.blockRecognitionFingerprints(id, "candidate",
                    sourceRevision, saved.artifactRevision(), List.of(other.block())));
            assertEquals(publishedRevision, store.artifactRevision(store.read(id, source, info.getTextContent()).orElseThrow()));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,
                    () -> files.confirmMatchingBlockFormulas(id, "candidate", sourceRevision, candidateRevision, previews));
            verify(mapper, never()).updateById(any(FileInfo.class));
            verifyNoInteractions(events);

            var publishedPlan = files.planBlockRecognition(id, "published", sourceRevision, publishedRevision);
            var publishedSaved = files.confirmMatchingBlockFormulas(id, "published", sourceRevision, publishedRevision, Map.of(
                    publishedPlan.targets().getFirst(), recognizedFormula("s=5"),
                    publishedPlan.targets().getLast(), recognizedFormula("t=6")));
            assertEquals(2, publishedSaved.confirmed());
            assertEquals(publishedSaved.artifactRevision(), store.artifactRevision(store.read(id, source, info.getTextContent()).orElseThrow()));
            assertEquals(saved.artifactRevision(), store.artifactRevision(store.readPendingScan(id, source).orElseThrow()));
            verify(mapper).updateById(any(FileInfo.class));
            verify(events).publishEvent(any(KnowledgeChangedEvent.class));
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    private static Block batchFormula(String id, String latex) {
        return new Block(id, "formula", "Synthetic formula crop", "", 1, new double[]{15, 40, 35, 60},
                120, 160, .4, "uncertain_formula", false, -1, -1, 0, null, latex, "needs_review", null);
    }

    private static Extraction formulaReport(String sourceRevision, List<Block> blocks) {
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", blocks)),
                new QualityReport(1, 1, 1, 0, .8, List.of(), false, true)));
    }

    private static DocumentBlockRecognition.Preview recognizedFormula(String latex) {
        return new DocumentBlockRecognition.Preview(latex, "formula", "vision");
    }

    @Test void recognitionUsesOnlyExactOriginalPixelsAndLeavesBothReportVersionsUnchanged(@TempDir Path work) throws Exception {
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("synthetic.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                stream.setNonStrokingColor(Color.RED);
                stream.addRect(15, 100, 20, 20);
                stream.fill();
                stream.setNonStrokingColor(Color.BLUE);
                stream.addRect(15, 82, 20, 18);
                stream.fill();
            }
            pdf.save(source.toFile());
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var store = new DocumentExtractionStore();
        var accepted = new Block("accepted", "para", "Existing verified text", "Existing verified text", 1,
                new double[]{15, 60, 35, 78}, 120, 160, .99, "accepted", true, -1, -1);
        var saved = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", List.of(accepted, pendingBlock()))),
                new QualityReport(1, 1, 1, 0, .8, List.of(), false, true)));
        long id = 17L;
        store.save(id, source, saved);
        store.savePendingScan(id, source, saved);
        var info = new FileInfo();
        info.setId(id);
        info.setOriginName("Synthetic original");
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextStatus("ok");
        info.setTextContent(saved.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var events = mock(ApplicationEventPublisher.class);
        var files = new FileStorageService(mapper, null, null, null, null, null, events, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);
        when(ocr.recognize(any(byte[].class), any(Duration.class))).thenAnswer(call -> {
            byte[] crop = call.getArgument(0);
            var image = ImageIO.read(new ByteArrayInputStream(crop));
            assertTrue(image.getWidth() >= 83 && image.getWidth() <= 85);
            assertTrue(image.getHeight() >= 83 && image.getHeight() <= 85);
            assertEquals(Color.RED.getRGB(), image.getRGB(image.getWidth() / 2, image.getHeight() / 2));
            return new DocumentOcrClient.Result("synthetic", "1", image.getWidth(), image.getHeight(),
                    List.of(new DocumentOcrClient.Block("crop", "para", "Visible OCR text", new double[]{0, 0, 5, 5}, .99, 3)), List.of());
        });
        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(saved);
        try {
            assertThrows(IllegalStateException.class, () -> files.recognizeExtractionBlock(id, new FileStorageService.BlockRecognitionRequest(
                    "candidate", sourceRevision, "f".repeat(64), 1, "pending", "ocr")));
            assertThrows(IllegalStateException.class, () -> files.recognizeExtractionBlock(id, new FileStorageService.BlockRecognitionRequest(
                    "candidate", sourceRevision, revision, 1, "accepted", "ocr")));
            assertThrows(IllegalArgumentException.class, () -> files.recognizeExtractionBlock(id, new FileStorageService.BlockRecognitionRequest(
                    "published", sourceRevision, revision, 1, "pending", "unknown")));
            verifyNoInteractions(ocr, deepSeek, vision);
            assertEquals(new DocumentBlockRecognition.Preview("Visible OCR text", "text", "ocr"),
                    files.recognizeExtractionBlock(id, new FileStorageService.BlockRecognitionRequest(
                            "candidate", sourceRevision, revision, 1, "pending", "ocr")));
            assertEquals(revision, store.artifactRevision(store.readPendingScan(id, source).orElseThrow()));
            assertEquals(revision, store.artifactRevision(store.read(id, source, info.getTextContent()).orElseThrow()));
            verify(ocr, times(1)).recognize(any(byte[].class), any(Duration.class));
            verify(mapper, never()).updateById(any(FileInfo.class));
            verifyNoInteractions(deepSeek, vision, events);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    @Test void cloudReviewReadsOnlyThePinnedFormulaCropAndCommitsItsExactExistingLatex(@TempDir Path work) throws Exception {
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("cloud-formulas.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                stream.setNonStrokingColor(Color.RED);
                stream.addRect(15, 100, 20, 20);
                stream.fill();
                stream.setNonStrokingColor(Color.BLUE);
                stream.addRect(15, 82, 20, 18);
                stream.fill();
            }
            pdf.save(source.toFile());
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        String original = " x^2+\r\n 1 ";
        var published = formulaReport(sourceRevision, List.of(new Block("accepted", "para", "Indexed text", "Indexed text", 1,
                new double[]{15, 60, 35, 78}, 120, 160, .98, "accepted", true, -1, -1)));
        var candidate = formulaReport(sourceRevision, List.of(published.pages().getFirst().blocks().getFirst(),
                batchFormula("agree", original), batchFormula("different", "x^2+2"), batchFormula("invalid", "x_{"),
                batchFormula("placeholder", "x+\\text{?}"), batchBlock("prose", "low_confidence", new double[]{15, 40, 35, 60})));
        var store = new DocumentExtractionStore();
        long id = 31L;
        store.save(id, source, published);
        store.savePendingScan(id, source, candidate);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextStatus("ok");
        info.setTextContent(published.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var events = mock(ApplicationEventPublisher.class);
        var files = new FileStorageService(mapper, null, null, null, null, null, events, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(candidate);
        try {
            var plan = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision);
            assertEquals(List.of("agree", "different"), plan.targets().stream().map(target -> target.block().blockId()).toList());
            assertEquals(2, plan.skipped());
            var agreed = plan.targets().getFirst();
            var different = plan.targets().getLast();
            var wrong = new FileStorageService.BlockRecognitionTarget(agreed.block(), "different-fingerprint");
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () ->
                    files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, wrong));
            var evidence = files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, agreed);
            assertEquals(original, evidence.latex());
            assertTrue(evidence.possibleClipping(), "the synthetic red ink reaches the edges of the formula crop");
            var image = ImageIO.read(new ByteArrayInputStream(evidence.png()));
            assertTrue(image.getWidth() >= 83 && image.getWidth() <= 85);
            assertTrue(image.getHeight() >= 83 && image.getHeight() <= 85);
            assertEquals(Color.RED.getRGB(), image.getRGB(image.getWidth() / 2, image.getHeight() / 2));
            verifyNoInteractions(ocr, deepSeek, vision);

            var rejected = files.confirmCloudReviewedFormulas(id, "candidate", sourceRevision, revision,
                    Map.of(wrong, original, different, "changed content"));
            assertEquals(new FileStorageService.FormulaRecognitionConfirmation(0, revision), rejected);
            var saved = files.confirmCloudReviewedFormulas(id, "candidate", sourceRevision, revision, Map.of(agreed, evidence.latex()));
            assertEquals(1, saved.confirmed());
            assertNotEquals(revision, saved.artifactRevision());
            var blocks = store.readPendingScan(id, source).orElseThrow().pages().getFirst().blocks();
            var reviewed = blocks.get(1);
            assertEquals(original, reviewed.latex());
            assertEquals("recognized", reviewed.latexStatus());
            assertTrue(reviewed.indexed());
            assertEquals(DocumentBlockReview.CLOUD_FORMULA_REVIEW, DocumentBlockReview.automaticFormulaDecision(reviewed));
            assertTrue(DocumentBlockReview.isResolved(reviewed));
            assertFalse(DocumentBlockReview.hasManualDecision(reviewed));
            assertFalse(blocks.get(2).indexed());
            assertEquals(List.of(different), files.planCloudFormulaReview(id, "candidate", sourceRevision, saved.artifactRevision()).targets());
            assertEquals(store.artifactRevision(published), store.artifactRevision(store.read(id, source, info.getTextContent()).orElseThrow()));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () ->
                    files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, different));
            verify(mapper, never()).updateById(any(FileInfo.class));
            verifyNoInteractions(events);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    @Test void formulaReviewAndRecognitionReuseTheSameVerifiedWiderSourceCrop(@TempDir Path work) throws Exception {
        long id = 32L;
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("formula-crop.pdf");
        double[] complete = {12, 42, 108, 62};
        double[] narrow = {20, 39, 73, 58};
        DocumentMediaAssets.Asset completeAsset;
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                stream.addRect(15, 108, 10, 6);
                stream.addRect(69, 108, 12, 6);
                stream.addRect(99, 108, 5, 6);
                stream.addRect(5, 119, 108, 1);
                stream.fill();
            }
            pdf.save(source.toFile());
            completeAsset = new DocumentMediaAssets(id, source).pdf(pdf, 1, complete);
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var accepted = new Block("accepted", "para", "Synthetic surrounding text", "Synthetic surrounding text", 1,
                new double[]{12, 66, 90, 75}, 120, 160, .99, "accepted", true, -1, -1);
        var figure = new Block("same-row", "figure", "Synthetic formula region", "Synthetic formula region", 1,
                complete, 120, 160, .99, "recognized", true, -1, -1, 0, completeAsset.src(), null, null, null);
        var formula = new Block("same-row", "formula", "", "", 1, narrow, 120, 160, .9,
                "uncertain_formula", false, -1, -1, 0, null, "x+y+z", "needs_review", null);
        var published = formulaReport(sourceRevision, List.of(accepted, figure));
        var candidate = formulaReport(sourceRevision, List.of(accepted, formula, batchFormula("other", "2+3")));
        var store = new DocumentExtractionStore();
        store.save(id, source, published);
        store.savePendingScan(id, source, candidate);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextContent(published.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var files = new FileStorageService(mapper, null, null, null, null, null, null, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);
        when(ocr.recognize(any(byte[].class), any(Duration.class))).thenAnswer(call -> {
            assertArrayEquals(completeAsset.png(), call.getArgument(0, byte[].class));
            return new DocumentOcrClient.Result("synthetic", "1", 400, 83,
                    List.of(new DocumentOcrClient.Block("crop", "para", "x + y + z", new double[]{1, 1, 15, 15}, .99, 3)), List.of());
        });

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(candidate);
        try {
            var only = new FileStorageService.BlockRecognitionRef(1, formula.id());
            var plan = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision, only);
            assertEquals(1, plan.targets().size());
            var preview = files.extractionBlockCrop(id, 1, formula.id(), sourceRevision, "candidate", revision);
            assertTrue(preview.formula());
            assertTrue(preview.reused());
            assertFalse(preview.possibleClipping());
            assertArrayEquals(completeAsset.png(), preview.png());
            var evidence = files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, plan.targets().getFirst());
            assertArrayEquals(preview.png(), evidence.png());
            assertFalse(evidence.possibleClipping());
            var request = new FileStorageService.BlockRecognitionRequest("candidate", sourceRevision, revision, 1, formula.id(), "ocr");
            files.recognizeExtractionBlock(id, request);

            var ambiguousFormula = new Block("also-matches", "formula", "", "", 1, complete, 120, 160, .99,
                    "accepted", true, -1, -1, 0, null, "x+y+z", "recognized", null);
            var ambiguous = formulaReport(sourceRevision, List.of(accepted, figure, ambiguousFormula));
            store.save(id, source, ambiguous);
            info.setTextContent(ambiguous.text());
            var unverified = files.extractionBlockCrop(id, 1, formula.id(), sourceRevision, "candidate", revision);
            assertFalse(unverified.reused());
            assertTrue(unverified.possibleClipping());
            assertTrue(files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision,
                    plan.targets().getFirst()).possibleClipping());
            assertThrows(FileStorageService.IncompleteFormulaCrop.class, () -> files.recognizeExtractionBlock(id, request));
            verify(ocr, times(1)).recognize(any(byte[].class), any(Duration.class));
            verifyNoInteractions(deepSeek, vision);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    @Test void formulaPaddingRecoversBothClippedInkAndASeparatedClosingMarkWithoutIncludingProse(@TempDir Path work) throws Exception {
        long id = 33L;
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("formula-padding.pdf");
        double[] isolatedRect = {22, 42, 80, 58};
        double[] crowdedRect = {22, 102, 80, 118};
        byte[] isolatedOriginal;
        byte[] crowdedOriginal;
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                paintRegion(stream, Color.BLACK, new double[]{26, 47, 48, 51});
                paintRegion(stream, Color.BLACK, new double[]{61, 47, 65, 60});
                paintRegion(stream, Color.RED, new double[]{82, 46, 84, 53});
                paintRegion(stream, Color.BLUE, new double[]{24, 67, 60, 72});
                paintRegion(stream, Color.BLUE, new double[]{90, 45, 108, 54});

                paintRegion(stream, Color.BLACK, new double[]{26, 107, 48, 111});
                paintRegion(stream, Color.BLACK, new double[]{61, 107, 65, 120});
                paintRegion(stream, Color.RED, new double[]{82, 106, 84, 113});
                paintRegion(stream, Color.BLUE, new double[]{24, 119, 60, 125});
                paintRegion(stream, Color.BLUE, new double[]{81, 104, 110, 116});
            }
            pdf.save(source.toFile());
            isolatedOriginal = DocumentMediaAssets.pdfPng(pdf, 1, isolatedRect);
            crowdedOriginal = DocumentMediaAssets.pdfPng(pdf, 1, crowdedRect);
        }
        assertTrue(DocumentMediaAssets.formulaTouchesCropBoundary(isolatedOriginal));
        assertFalse(hasCropColor(isolatedOriginal, Color.RED), "the original right edge falls in whitespace before the closing mark");
        assertTrue(DocumentMediaAssets.formulaTouchesCropBoundary(crowdedOriginal));

        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var below = acceptedProse("below", new double[]{24, 67, 60, 72});
        var right = acceptedProse("right", new double[]{90, 45, 108, 54});
        var crowdedBelow = acceptedProse("crowded-below", new double[]{24, 118, 60, 125});
        var crowdedRight = acceptedProse("crowded-right", new double[]{80, 104, 110, 116});
        var published = formulaReport(sourceRevision, List.of(below, right, crowdedBelow, crowdedRight));
        var candidate = formulaReport(sourceRevision, List.of(
                pendingFormula("isolated", isolatedRect), below, right,
                pendingFormula("crowded", crowdedRect), crowdedRight));
        var store = new DocumentExtractionStore();
        store.save(id, source, published);
        store.savePendingScan(id, source, candidate);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextContent(published.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var files = new FileStorageService(mapper, null, null, null, null, null, null, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(candidate);
        try {
            var plan = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision);
            assertEquals(List.of("isolated", "crowded"), plan.targets().stream().map(target -> target.block().blockId()).toList());

            var expanded = files.extractionBlockCrop(id, 1, "isolated", sourceRevision, "candidate", revision);
            assertTrue(expanded.formula());
            assertFalse(expanded.reused());
            assertFalse(expanded.possibleClipping());
            assertTrue(hasCropColor(expanded.png(), Color.RED));
            assertFalse(hasCropColor(expanded.png(), Color.BLUE));
            var cloud = files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, plan.targets().getFirst());
            assertArrayEquals(expanded.png(), cloud.png());
            assertFalse(cloud.possibleClipping());

            var held = files.extractionBlockCrop(id, 1, "crowded", sourceRevision, "candidate", revision);
            assertTrue(held.possibleClipping());
            assertFalse(hasCropColor(held.png(), Color.BLUE));
            assertArrayEquals(crowdedOriginal, held.png());
            var heldCloud = files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, plan.targets().getLast());
            assertArrayEquals(held.png(), heldCloud.png());
            assertTrue(heldCloud.possibleClipping());
            assertThrows(FileStorageService.IncompleteFormulaCrop.class, () -> files.recognizeExtractionBlock(id,
                    new FileStorageService.BlockRecognitionRequest("candidate", sourceRevision, revision, 1, "crowded", "ocr")));
            verifyNoInteractions(ocr, deepSeek, vision);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    private static void paintRegion(PDPageContentStream stream, Color color, double[] rect) throws java.io.IOException {
        stream.setNonStrokingColor(color);
        stream.addRect((float) rect[0], (float) (160 - rect[3]), (float) (rect[2] - rect[0]), (float) (rect[3] - rect[1]));
        stream.fill();
    }

    @Test void manualCropSurvivesSiblingEditsAndInvalidatesOnlyItsOwnRecognitionEvidence(@TempDir Path work) throws Exception {
        long id = 34L;
        Path source = Files.createDirectories(work.resolve("uploads")).resolve("manual-formula-crop.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                paintRegion(stream, Color.BLACK, new double[]{21, 24, 25, 27});
                paintRegion(stream, Color.RED, new double[]{38, 24, 42, 27});
                paintRegion(stream, Color.BLACK, new double[]{41, 60, 49, 63});
            }
            pdf.save(source.toFile());
        }
        String sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        var formula = pendingFormula("formula", new double[]{16, 20, 31, 32});
        var missing = pendingFormula("missing-area", null);
        var sibling = batchBlock("sibling", "low_confidence", new double[]{12, 90, 25, 100});
        var report = formulaReport(sourceRevision, List.of(formula, missing, sibling));
        var store = new DocumentExtractionStore();
        store.save(id, source, report);
        store.savePendingScan(id, source, report);
        var info = new FileInfo();
        info.setId(id);
        info.setStoreName(source.getFileName().toString());
        info.setExt("pdf");
        info.setTextContent(report.text());
        var mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(id)).thenReturn(info);
        var files = new FileStorageService(mapper, null, null, null, null, null, null, null, null, null);
        files.setExtractionStore(store);
        files.setBlockRecognition(recognition);

        String priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        String revision = store.artifactRevision(report);
        try {
            var formulaRef = new FileStorageService.BlockRecognitionRef(1, formula.id());
            var siblingRef = new FileStorageService.BlockRecognitionRef(1, sibling.id());
            var initialFingerprints = files.blockRecognitionFingerprints(id, "candidate", sourceRevision, revision,
                    List.of(formulaRef, siblingRef));
            var initialTarget = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision).targets().getFirst();
            var initial = files.formulaCropRegion(id, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                    revision, 1, formula.id(), null));
            assertFalse(initial.manual());
            assertArrayEquals(formula.rect(), initial.rect());
            assertNull(files.formulaCropRegion(id, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                    revision, 1, missing.id(), null)).rect());

            double[] selected = {15, 17, 47, 35};
            var saved = files.saveFormulaCropRegion(id, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                    revision, 1, formula.id(), selected, initial.cropRevision()));
            assertTrue(saved.manual());
            assertFalse(saved.possibleClipping());
            assertArrayEquals(selected, saved.rect());
            assertNotEquals(saved.cropRevision(), initial.cropRevision());
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.saveFormulaCropRegion(id,
                    new FileStorageService.FormulaCropRequest("candidate", sourceRevision, revision, 1, formula.id(),
                            formula.rect(), initial.cropRevision())));
            assertEquals(revision, store.artifactRevision(store.readPendingScan(id, source).orElseThrow()));
            assertFalse(files.formulaCropRegion(id, new FileStorageService.FormulaCropRequest("published", sourceRevision,
                    revision, 1, formula.id(), null)).manual());

            var preview = files.extractionBlockCrop(id, 1, formula.id(), sourceRevision, "candidate", revision);
            assertTrue(preview.manual());
            assertTrue(hasCropColor(preview.png(), Color.RED));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,
                    () -> files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, initialTarget));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.recognizeSelectedExtractionBlock(id,
                    new FileStorageService.BlockRecognitionRequest("candidate", sourceRevision, revision, 1, formula.id(), "vision"),
                    initialTarget.fingerprint()));
            assertEquals(0, files.confirmCloudReviewedFormulas(id, "candidate", sourceRevision, revision,
                    Map.of(initialTarget, formula.latex())).confirmed());
            var target = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision).targets().getFirst();
            assertArrayEquals(preview.png(), files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, target).png());
            var currentFingerprints = files.blockRecognitionFingerprints(id, "candidate", sourceRevision, revision,
                    List.of(formulaRef, siblingRef));
            assertNotEquals(initialFingerprints.get(formulaRef), currentFingerprints.get(formulaRef));
            assertEquals(initialFingerprints.get(siblingRef), currentFingerprints.get(siblingRef));

            double[] recovered = {36, 56, 55, 68};
            files.saveFormulaCropRegion(id, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                    revision, 1, missing.id(), recovered, ""));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.saveFormulaCropRegion(id,
                    new FileStorageService.FormulaCropRequest("candidate", sourceRevision, revision, 1, missing.id(),
                            selected, "")));
            var recoveredTarget = files.planCloudFormulaReview(id, "candidate", sourceRevision, revision).targets().getLast();
            assertEquals(missing.id(), recoveredTarget.block().blockId());
            assertArrayEquals(files.extractionBlockImage(id, 1, missing.id(), sourceRevision, "candidate", revision),
                    files.cloudFormulaReviewEvidence(id, "candidate", sourceRevision, revision, recoveredTarget).png());
            assertThrows(IllegalArgumentException.class, () -> files.saveFormulaCropRegion(id,
                    new FileStorageService.FormulaCropRequest("candidate", sourceRevision, revision, 1, formula.id(),
                            new double[]{0, 0, 121, 70})));

            var reviewed = files.reviewExtractionBlock(id, new FileStorageService.BlockReview("candidate", sourceRevision, revision,
                    1, sibling.id(), "confirm", "Updated synthetic text", "text", null));
            String changedRevision = (String) reviewed.get("artifactRevision");
            var carried = files.formulaCropRegion(id, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                    changedRevision, 1, formula.id(), null));
            assertTrue(carried.manual());
            assertArrayEquals(selected, carried.rect());
            assertEquals(saved.cropRevision(), carried.cropRevision());
            assertEquals(target.fingerprint(), files.planCloudFormulaReview(id, "candidate", sourceRevision,
                    changedRevision).targets().getFirst().fingerprint());
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.saveFormulaCropRegion(id,
                    new FileStorageService.FormulaCropRequest("candidate", sourceRevision, revision, 1, formula.id(), selected)));

            String mixed = "Synthetic explanation\n\n$$\nx=1\n$$";
            var replaced = files.reviewExtractionBlock(id, new FileStorageService.BlockReview("candidate", sourceRevision, changedRevision,
                    1, formula.id(), "confirm", mixed, "markdown", null));
            var savedBlock = (Block) replaced.get("block");
            assertEquals("markdown", savedBlock.type());
            assertTrue(savedBlock.indexed());
            assertArrayEquals(selected, savedBlock.rect());
            assertTrue(savedBlock.markdown().contains("x=1"));
            assertFalse(store.read(id, source, report.text()).orElseThrow().markdown().contains("Synthetic explanation"));
            verifyNoInteractions(ocr, deepSeek, vision);
        } finally { System.setProperty("user.dir", priorDirectory); }
    }

    private static boolean hasCropColor(byte[] png, Color color) throws java.io.IOException {
        var image = ImageIO.read(new ByteArrayInputStream(png));
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == color.getRGB()) return true;
            }
        }
        return false;
    }

    private static Block acceptedProse(String id, double[] rect) {
        return new Block(id, "para", "Adjacent synthetic prose", "Adjacent synthetic prose", 1,
                rect, 120, 160, .99, "accepted", true, -1, -1);
    }

    private static Block pendingFormula(String id, double[] rect) {
        return new Block(id, "formula", "", "", 1, rect, 120, 160, .9,
                "uncertain_formula", false, -1, -1, 0, null, "x+y", "needs_review", null);
    }

    @Test void cloudProviderReceivesATemporaryPngAndPreservesCodeLayout() {
        byte[] png = {1, 2, 3};
        var uploaded = new AtomicReference<Path>();
        when(deepSeek.recognize(any(Path.class), eq("png"), any(Duration.class))).thenAnswer(call -> {
            Path path = call.getArgument(0);
            uploaded.set(path);
            assertArrayEquals(png, Files.readAllBytes(path));
            return new DocumentDeepSeekOcrClient.Result(List.of(new DocumentDeepSeekOcrClient.Page(0,
                    "```java\n    if (ready) {\n        run();\n    }\n```", "stop")));
        });
        var result = recognition.recognize(png, pendingBlock(), "deepseek_ocr");
        assertEquals(new DocumentBlockRecognition.Preview("    if (ready) {\n        run();\n    }", "code", "deepseek_ocr"), result);
        assertFalse(Files.exists(uploaded.get()));
        verifyNoInteractions(ocr, vision);
    }

    @Test void truncatedCloudOutputIsNeverOfferedForReview() {
        when(deepSeek.recognize(any(Path.class), eq("png"), any(Duration.class))).thenReturn(
                new DocumentDeepSeekOcrClient.Result(List.of(new DocumentDeepSeekOcrClient.Page(0, "Partial text", "length"))));
        assertThrows(IllegalStateException.class, () -> recognition.recognize(new byte[]{1}, pendingBlock(), "deepseek_ocr"));
    }

    @Test void visionUsesCurrentFormulaValidationForThePreview() {
        byte[] png = {1};
        when(vision.recognizePage(same(png), any(Duration.class))).thenReturn(new DocumentStructureClient.Result(1000, 1000,
                List.of(new DocumentStructureClient.Block("formula", "", new double[]{0, 0, 500, 100}, null, 0, List.of(), "x^2+1")), List.of()));
        assertEquals(new DocumentBlockRecognition.Preview("x^2+1", "formula", "vision"), recognition.recognize(png, pendingBlock(), "vision"));
        verifyNoInteractions(ocr, deepSeek);
    }

    @Test void interactiveEpubCodeSelectsOneExplicitProgramAndRejectsAmbiguousStructures() {
        String asset="assets/"+"1".repeat(64)+".png";
        var marker=new Block("p1-b5-local-scan","code","old","old",1,null,0,0,.6,"local_scan_review",false,-1,-1,0,
                asset,null,null,"；结果：needs_review；尝试次数：1",null,-1,-1,
                new Presentation(null,"block",null,null,null,"local-scan:"+EpubImageOcr.PROFILE+":"+asset));
        byte[] png={9,8,7};
        String code="    if (flag) {\n        update();\n    }";
        var program=new DocumentStructureClient.Block("code",code,new double[]{5,5,50,30},.95,0,List.of(),"");
        var label=new DocumentStructureClient.Block("para","Sample diagram label",new double[]{5,34,45,45},.93,0,List.of(),"");
        when(vision.recognizePage(same(png),any())).thenReturn(
                new DocumentStructureClient.Result(100,100,List.of(label,program),List.of()),
                new DocumentStructureClient.Result(100,100,List.of(program,label,program),List.of()),
                new DocumentStructureClient.Result(100,100,List.of(label),List.of()));
        assertEquals(new DocumentBlockRecognition.Preview(code,"code","vision"),recognition.recognizeSingleCrop(png,marker,"vision"));
        assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,()->recognition.recognizeSingleCrop(png,marker,"vision"));
        assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,()->recognition.recognizeSingleCrop(png,marker,"vision"));
        when(deepSeek.recognize(any(Path.class),eq("png"),any())).thenReturn(new DocumentDeepSeekOcrClient.Result(
                List.of(new DocumentDeepSeekOcrClient.Page(0,"\u0060\u0060\u0060c\n"+code+"\n\u0060\u0060\u0060","stop"))));
        assertEquals(new DocumentBlockRecognition.Preview(code,"code","deepseek_ocr"),recognition.recognizeSingleCrop(png,marker,"deepseek_ocr"));
        // A user-selected external Tesseract service keeps its standard OCR protocol.
        when(ocr.localTarget()).thenReturn(null);
        when(ocr.recognize(same(png),any())).thenReturn(new DocumentOcrClient.Result("custom","1",100,100,List.of(
                new DocumentOcrClient.Block("p","para",code,new double[]{1,1,99,99},.94,4)),List.of()));
        assertEquals(new DocumentBlockRecognition.Preview(code,"code","ocr"),recognition.recognizeSingleCrop(png,marker,"ocr"));
        verify(ocr,never()).recognize(any(),any(),any(),eq(true));
    }

    private static Block pendingBlock() {
        return new Block("pending", "para", "Old OCR sample", "Old OCR sample", 1,
                new double[]{15, 40, 35, 60}, 120, 160, .4, "low_confidence", false, -1, -1);
    }
}
