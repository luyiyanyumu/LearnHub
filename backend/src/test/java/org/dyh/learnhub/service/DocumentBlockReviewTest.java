package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.dyh.learnhub.common.KnowledgeChangedEvent;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentBlockReviewTest {
    @TempDir Path work;
    static final long FILE_ID = 42;
    private final DocumentExtractionStore store = new DocumentExtractionStore();
    private final ObjectMapper json = new ObjectMapper();
    private Path source;
    private String sourceRevision, priorDirectory;
    private FileInfo info;
    private FileStorageService files;
    private FileInfoMapper mapper;
    private ApplicationEventPublisher events;
    private DocumentTextService textService;
    private DocumentDecorativeFigureClient decorativeClient;

    @BeforeEach void setup() throws Exception {
        priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        source = Files.createDirectories(work.resolve("uploads")).resolve("synthetic.pdf");
        try (PDDocument pdf = new PDDocument()) {
            pdf.addPage(new PDPage(new PDRectangle(120, 160)));
            pdf.save(source.toFile());
        }
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info = new FileInfo();
        info.setId(FILE_ID);
        info.setOriginName("Synthetic original");
        info.setStoreName("synthetic.pdf");
        info.setExt("pdf");
        info.setTextStatus("ok");
        mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(FILE_ID)).thenReturn(info);
        events = mock(ApplicationEventPublisher.class);
        textService = mock(DocumentTextService.class);
        files = new FileStorageService(mapper, null, textService, null, null, null, events, null, null, null);
        decorativeClient = mock(DocumentDecorativeFigureClient.class);
        when(decorativeClient.configured()).thenReturn(true);
        files.setDecorativeFigureClient(decorativeClient);
    }

    @AfterEach void restore() {
        System.setProperty("user.dir", priorDirectory);
    }

    @Test void publishedReviewCanEditAndPersistTextWithExactSourceRevisionAndGeometry() throws Exception {
        var original = report(false, block("p1-rejected", "heading", "Old OCR sample", "low_confidence", null, null));
        publish(original);
        var revision = store.artifactRevision(original);
        assertThrows(IllegalStateException.class, () -> files.reviewExtractionBlock(FILE_ID,
                new FileStorageService.BlockReview("published", sourceRevision, "a".repeat(64), 1, "p1-rejected",
                        "confirm", "New heading", "text", null)));
        assertThrows(IllegalArgumentException.class, () -> review("published", revision, "p1-rejected", "confirm", "  ", "text"));
        verify(mapper, never()).updateById(any(FileInfo.class));

        var result = review("published", revision, "p1-rejected", "confirm", "New heading", "text");
        assertEquals("confirm", result.get("action"));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        var reviewed = saved.pages().getFirst().blocks().getLast();
        assertEquals("heading", reviewed.type());
        assertEquals("Old OCR sample", reviewed.rawText());
        assertEquals("New heading", reviewed.cleanText());
        assertTrue(reviewed.indexed());
        assertEquals("## New heading", reviewed.markdown());
        assertArrayEquals(new double[]{10, 40, 70, 60}, reviewed.rect());
        assertEquals(1, reviewed.page());
        assertEquals(0L, reviewCount("published"));
        assertEquals(result.get("artifactRevision"), store.artifactRevision(saved));
        var response = json.valueToTree(files.extractionForReview(FILE_ID));
        assertEquals(result.get("artifactRevision"), response.path("artifactRevision").asText());
        assertEquals(sourceRevision, response.path("sourceSha256").asText());
        assertFalse(response.path("pages").isEmpty());
        assertTrue(response.path("assets").isArray());
        assertFalse(saved.report().partial());
        assertFalse(response.path("report").path("partial").asBoolean(true));
        verify(mapper).updateById(any(FileInfo.class));
        verify(events).publishEvent(any(KnowledgeChangedEvent.class));
    }

    @Test void selectedConfirmationsReportSkippedItemsAndCommitOnlyPinnedChoicesOnce() throws Exception {
        var original = report(false,
                block("saved", "para", "Original candidate", "low_confidence", null, null),
                block("new-code", "code", "Old program", "low_confidence", null, null),
                block("failed", "para", "Must not be adopted", "low_confidence", null, null),
                block("bad-math", "formula", "a=?", "uncertain", "a=?", "needs_review"),
                block("unselected", "heading", "Unselected candidate", "low_confidence", null, null));
        publish(original);
        String revision = store.artifactRevision(original);
        var refs = List.of("saved", "new-code", "failed", "bad-math", "p1-native", "missing").stream()
                .map(id -> new FileStorageService.BlockRecognitionRef(1, id)).toList();
        java.util.function.BiFunction<FileStorageService.BlockRecognitionTarget, Boolean, DocumentBlockRecognitionJobs.Item> candidates =
                (target, required) -> switch (target.block().blockId()) {
                    case "failed" -> new DocumentBlockRecognitionJobs.Item(1, "failed", null, "识别失败");
                    case "new-code" -> new DocumentBlockRecognitionJobs.Item(1, "new-code",
                            new DocumentBlockRecognition.Preview("```java\n    return 7;\n```", "code", "ocr"), null);
                    default -> null;
                };
        var dryRun = new FileStorageService.SelectedConfirmations("published", sourceRevision, revision, refs, "job", true);
        var preview = files.confirmSelected(FILE_ID, dryRun, candidates);
        assertEquals(revision, preview.artifactRevision());
        assertEquals(2, preview.confirmable());
        assertEquals(1, preview.recognized());
        assertEquals(0, preview.confirmed());
        assertEquals(List.of("failed", "bad-math", "p1-native", "missing"),
                preview.skipped().stream().map(FileStorageService.ConfirmationSkip::blockId).toList());
        assertTrue(preview.skipped().stream().allMatch(item -> item.reason() != null && !item.reason().isBlank()));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
        assertEquals(revision, store.artifactRevision(store.read(FILE_ID, source, info.getTextContent()).orElseThrow()));

        var apply = new FileStorageService.SelectedConfirmations("published", sourceRevision, revision, refs, "job", false);
        var result = files.confirmSelected(FILE_ID, apply, candidates);
        assertEquals(2, result.confirmed());
        assertEquals(preview.skipped(), result.skipped());
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        assertEquals(result.artifactRevision(), store.artifactRevision(saved));
        assertNotEquals(revision, result.artifactRevision());
        assertTrue(saved.text().contains("Existing verified text"));
        assertTrue(saved.text().contains("Original candidate"));
        assertFalse(saved.text().contains("Old program"));
        assertFalse(saved.text().contains("Must not be adopted"));
        assertFalse(saved.text().contains("Unselected candidate"));
        var code = saved.pages().getFirst().blocks().get(2);
        assertEquals("Old program", code.rawText());
        assertEquals("    return 7;", code.cleanText());
        assertEquals("```java\n    return 7;\n```", code.markdown());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.confirmSelected(FILE_ID, apply, candidates));
        verify(mapper).updateById(any(FileInfo.class));
        verify(events).publishEvent(any(KnowledgeChangedEvent.class));
    }

    @Test void selectedFormulaNeedsCompleteLatexAndDoesNotChangeTypeOrUseUnverifiedPhysicalRegions() throws Exception {
        var original = report(false, block("good", "formula", "x=2", "uncertain", "x=2", "needs_review"),
                new Block("bad-region", "formula", "x=3", "x=3", 1, null, 120, 160, .5, "uncertain", false,
                        -1, -1, 0, null, "x=3", "needs_review", null),
                block("changed-type", "formula", "x=4", "uncertain", "x=4", "needs_review"));
        publish(original);
        var refs = List.of("good", "bad-region", "changed-type").stream()
                .map(id -> new FileStorageService.BlockRecognitionRef(1, id)).toList();
        var request = new FileStorageService.SelectedConfirmations("published", sourceRevision,
                store.artifactRevision(original), refs, null, false);
        var result = files.confirmSelected(FILE_ID, request, (target, required) ->
                "changed-type".equals(target.block().blockId()) ? new DocumentBlockRecognitionJobs.Item(1, "changed-type",
                        new DocumentBlockRecognition.Preview("not math", "text", "ocr"), null) : null);
        assertEquals(1, result.confirmed());
        assertEquals(List.of("bad-region", "changed-type"), result.skipped().stream().map(FileStorageService.ConfirmationSkip::blockId).toList());
        assertTrue(store.read(FILE_ID, source, info.getTextContent()).orElseThrow().text().contains("x=2"));
    }

    @Test void batchContentPreviewsThenWritesRecognizedAndPendingBlocksWithoutReplacingTheOriginal() throws Exception {
        var formula = new Block("p1-reviewed", "formula", "x=1", "x=1", 1, new double[]{10, 35, 65, 42},
                120, 160, .96, "accepted", true, -1, -1, 0, null, "x=1", "recognized", null);
        var original = report(false, formula, block("p1-noise", "para", "Synthetic OCR noise", "low_confidence", null, null));
        publish(original);
        byte[] beforeSource = Files.readAllBytes(source);
        var snapshot = files.readBatchContent(FILE_ID, "latest", List.of(1));
        var previewRequest = new FileStorageService.BatchContentRequest(snapshot.version(), snapshot.sourceRevision(),
                snapshot.artifactRevision(), List.of(
                new FileStorageService.BatchContentChange(1, "p1-native", "replace", "text", "Corrected text", null),
                new FileStorageService.BatchContentChange(1, "p1-reviewed", "replace", "code", "x = 1", "python"),
                new FileStorageService.BatchContentChange(1, "p1-noise", "exclude", null, null, null)));

        var preview = files.previewBatchContent(FILE_ID, previewRequest);
        assertEquals("published", snapshot.version());
        assertEquals(List.of("p1-native", "p1-reviewed", "p1-noise"), snapshot.blocks().stream()
                .map(FileStorageService.BatchContentBlock::blockId).toList());
        assertEquals("Existing verified text", preview.changes().getFirst().before());
        assertTrue(preview.changes().get(1).after().startsWith("```python\n"));
        assertEquals("", preview.changes().getLast().after());
        assertEquals(snapshot.artifactRevision(), files.readBatchContent(FILE_ID, "published", List.of(1)).artifactRevision());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events, textService);

        assertEquals(preview, files.applyBatchContent(FILE_ID, previewRequest));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        assertEquals("Existing verified text", blocks.getFirst().rawText());
        assertEquals("Corrected text", blocks.getFirst().cleanText());
        assertEquals("code", blocks.get(1).type());
        assertEquals("x=1", blocks.get(1).rawText());
        assertArrayEquals(formula.rect(), blocks.get(1).rect());
        assertEquals(DocumentBlockReview.EXCLUDED, blocks.getLast().quality());
        assertEquals(1, saved.completedPages());
        assertEquals(preview.artifactRevision(), store.artifactRevision(saved));
        assertArrayEquals(beforeSource, Files.readAllBytes(source));
        verify(mapper).updateById(any(FileInfo.class));
        verify(events).publishEvent(any(KnowledgeChangedEvent.class));
        verifyNoInteractions(textService);
    }

    @Test void batchContentRejectsDuplicateOrInvalidItemsAndKeepsCandidateChangesUnpublished() throws Exception {
        var published = report(false);
        publish(published);
        var candidate = report(false, block("p1-candidate", "heading", "A candidate heading", "low_confidence", null, null));
        store.savePendingScan(FILE_ID, source, candidate);
        var snapshot = files.readBatchContent(FILE_ID, "latest", List.of(1));
        assertEquals("candidate", snapshot.version());
        var replacement = new FileStorageService.BatchContentChange(1, "p1-candidate", "replace", "text", "New heading", null);
        var invalid = new FileStorageService.BatchContentChange(1, "p1-native", "exclude", null, null, null);
        assertThrows(IllegalArgumentException.class, () -> files.applyBatchContent(FILE_ID,
                new FileStorageService.BatchContentRequest("candidate", sourceRevision, snapshot.artifactRevision(),
                        List.of(replacement, replacement))));
        assertThrows(IllegalArgumentException.class, () -> files.applyBatchContent(FILE_ID,
                new FileStorageService.BatchContentRequest("candidate", sourceRevision, snapshot.artifactRevision(),
                        List.of(replacement, invalid))));
        assertEquals(snapshot.artifactRevision(), files.readBatchContent(FILE_ID, "candidate", List.of(1)).artifactRevision());

        var request = new FileStorageService.BatchContentRequest("candidate", sourceRevision, snapshot.artifactRevision(),
                List.of(replacement));
        var committed = files.applyBatchContent(FILE_ID, request);
        assertThrows(IllegalStateException.class, () -> files.applyBatchContent(FILE_ID, request));
        assertEquals(committed.artifactRevision(), files.readBatchContent(FILE_ID, "candidate", List.of(1)).artifactRevision());
        assertEquals(store.artifactRevision(published), files.readBatchContent(FILE_ID, "published", List.of(1)).artifactRevision());
        assertEquals(published.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events, textService);
    }

    @Test void batchContentRefusesUnfinishedPagesAndDoesNotApplyNoOpEdits() throws Exception {
        var unchanged = report(false);
        publish(unchanged);
        var request = new FileStorageService.BatchContentRequest("published", sourceRevision, store.artifactRevision(unchanged),
                List.of(new FileStorageService.BatchContentChange(1, "p1-native", "replace", "text", "Existing verified text", null)));
        assertTrue(files.applyBatchContent(FILE_ID, request).changes().isEmpty());
        assertThrows(IllegalStateException.class, () -> files.readBatchContent(FILE_ID, "published", List.of(2)));
        var incomplete = report(true, block("boundary", "markdown", "", "character_limit", null, null));
        store.savePendingScan(FILE_ID, source, incomplete);
        assertThrows(IllegalStateException.class, () -> files.readBatchContent(FILE_ID, "candidate", List.of(1)));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events, textService);
    }

    @Test void historicalLayoutNoticesDoNotKeepCompletePublishedReportPartial() throws Exception {
        var base = report(false);
        var sourceImage = decorativeAsset();
        var page = base.pages().getFirst();
        var figure = new Block("figure", "figure", "", "", 1, new double[]{10, 40, 70, 60},
                120, 160, null, "failed", false, -1, -1, 0, sourceImage, null, null, null);
        var report = new QualityReport(1, 1, 1, 0, null, List.of(
                "第 1 页 DeepSeek OCR 的识别内容或版面坐标待核对",
                "已复用同一原件中第 1 页已发布的识别结果"), false, true);
        var archived = DocumentMarkdownWriter.render(new Extraction("ok", base.text(), base.chars(), null, sourceRevision,
                DEEPSEEK_OCR_PIPELINE_VERSION, List.of(new Page(1, 120, 160, "pt", DEEPSEEK_OCR_METHOD,
                List.of(page.blocks().getFirst(), figure))), report));
        publish(archived);
        String revision = store.artifactRevision(archived);

        var response = json.valueToTree(files.extractionForReview(FILE_ID));
        assertFalse(response.path("report").path("partial").asBoolean(true));
        assertEquals(2, response.path("report").path("warnings").size());
        assertEquals(revision, response.path("artifactRevision").asText());
        assertFalse(((QualityReport) files.markdownOf(FILE_ID, "published", sourceRevision, revision).get("report")).partial());
        assertEquals(0, reviewCount("published"));
        assertFalse(store.readCoverage(FILE_ID, source, Files.size(source), archived.text()).orElseThrow().partial());
        assertTrue(store.read(FILE_ID, source, archived.text()).orElseThrow().report().partial());

        var assetDirectory = DocumentExtractionStore.reportPath(source, FILE_ID, archived.text()).resolveSibling("assets");
        Files.move(assetDirectory.resolve(sourceImage.substring("assets/".length())), assetDirectory.resolve("missing.png"));
        assertTrue(store.readCoverage(FILE_ID, source, Files.size(source), archived.text()).orElseThrow().partial());
        assertTrue(json.valueToTree(files.extractionForReview(FILE_ID)).path("report").path("partial").asBoolean());
        assertEquals(1, reviewCount("published"));
        verifyNoInteractions(events, textService);
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    @Test void proseDraftPreviewMatchesTheSavedMarkdownWithoutWritingTheDraft() throws Exception {
        var original = report(false, block("p1-preview", "heading", "Original sample", "low_confidence", null, null));
        publish(original);
        String revision = store.artifactRevision(original);
        String sourceText = "Symbols $S=\\{(\\pi_1,\\pi_2)\\}$ and *literal* <sample>";
        String preview = DocumentBlockReview.preview(new DocumentBlockReview.Draft(
                "heading", 2, false, "text", sourceText, null));

        assertEquals("## Symbols $S=\\{(\\pi_1,\\pi_2)\\}$ and \\*literal\\* &lt;sample&gt;", preview);
        assertEquals(revision, store.artifactRevision(store.read(FILE_ID, source, info.getTextContent()).orElseThrow()));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events, textService);

        var saved = review("published", revision, "p1-preview", "confirm", sourceText, "text");
        assertEquals(preview, ((Block) saved.get("block")).markdown());
    }

    @Test void reviewingOfficeImageTextKeepsTheSourceImagesAndSettlesOnlyTheChosenMarkers() throws Exception {
        String asset = decorativeAsset();
        double[] rect = {10, 40, 70, 60};
        var blocks = new ArrayList<Block>(report(false).pages().getFirst().blocks());
        var warnings = new ArrayList<>(List.of("本次要求 Office 图片使用高精度扫描：" + DocumentStructureClient.PROFILE));
        for (String id : List.of("keep", "edit", "exclude", "blank")) {
            blocks.add(new Block(id, "figure", "", "", 1, rect, 120, 160, null,
                    "pending", false, -1, -1, 0, asset, null, null, null));
            String text = "blank".equals(id) ? "" : "Synthetic OCR " + id;
            blocks.add(new Block(id + "-local-scan", "para", text, text, 1, rect, 120, 160, .91,
                    text.isEmpty() ? "local_scan_review" : "accepted", !text.isEmpty(), -1, -1, 0, asset, null, null,
                    "；结果：needs_review；本任务尝试次数：1；尝试次数：1", null, -1, -1,
                    new Presentation(null, "annotation", null, null, null, "local-scan:" + DocumentStructureClient.PROFILE + ":" + asset)));
            warnings.add("区域 " + id + "：图片局部转写待核对");
        }
        var input = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "none", "text", blocks)),
                new QualityReport(1, 1, 0, 0, null, warnings, false, true)));
        publish(input);
        assertEquals(4L, reviewCount("published"));
        assertTrue(input.text().contains("Synthetic OCR keep"));
        String revision = store.artifactRevision(input);
        assertThrows(IllegalArgumentException.class, () -> review("published", revision, "keep-local-scan", "insert-image", null, null));
        assertThrows(IllegalArgumentException.class, () -> review("published", revision, "edit-local-scan", "confirm", "changed", "code"));

        var kept = review("published", revision, "keep-local-scan", "keep-image", null, null);
        var savedKeep = (Block) kept.get("block");
        assertTrue(savedKeep.indexed());
        assertEquals("Synthetic OCR keep", savedKeep.cleanText());
        assertEquals(asset, savedKeep.src());
        assertEquals("annotation", savedKeep.presentation().placement());
        assertEquals("已保留原图与已收录文字", savedKeep.latexMessage().substring(savedKeep.latexMessage().lastIndexOf('；') + 1));
        assertEquals(3L, reviewCount("published"));

        var edited = review("published", (String) kept.get("artifactRevision"), "edit-local-scan", "confirm", "Reviewed synthetic text", "text");
        var excluded = review("published", (String) edited.get("artifactRevision"), "exclude-local-scan", "exclude", null, null);
        assertEquals(1L, reviewCount("published"));
        var keepBlank = review("published", (String) excluded.get("artifactRevision"), "blank-local-scan", "keep-image", null, null);
        assertFalse(((Block) keepBlank.get("block")).indexed());
        assertEquals(0L, reviewCount("published"));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        assertFalse(saved.report().partial());
        assertEquals(warnings, saved.report().warnings());
        assertEquals(4, DocumentMediaProcessor.localScanProgress(saved).actualAttempted());
        assertEquals(4, saved.pages().getFirst().blocks().stream().filter(DocumentBlockReview::isFigure)
                .filter(block -> asset.equals(block.src())).count());
        assertTrue(saved.text().contains("Synthetic OCR keep"));
        assertTrue(saved.text().contains("Reviewed synthetic text"));
        assertFalse(saved.text().contains("Synthetic OCR exclude"));
        assertThrows(IllegalStateException.class, () -> review("published", (String) keepBlank.get("artifactRevision"),
                "keep-local-scan", "exclude", null, null));
    }

    @Test void reviewedFormulaAndProseRenderAndIndexTogetherAtTheOriginalRegion() throws Exception {
        var original = report(false,
                block("p1-mixed", "formula", "Original transcription", "non_text", "x^2", "needs_review"));
        publish(original);
        String revision = store.artifactRevision(original);
        String mixed = "Given $n>0$, the expression is\n$$\\sum_{i=1}^n i^2$$\n"
                + DocumentMarkdownWriter.literalText("Example: <img> *literal* ![label] $5.")
                + "\nThen evaluate \\(y=x^2\\).";
        String preview = DocumentBlockReview.preview(new DocumentBlockReview.Draft(
                "formula", 2, false, "markdown", mixed, null));

        assertTrue(preview.contains("$n>0$"));
        assertTrue(preview.contains("\n\n$$\n\\sum_{i=1}^n i^2\n$$\n\n"));
        assertTrue(preview.contains("&lt;img&gt; \\*literal\\* \\!\\[label\\] \\$5."));
        assertTrue(preview.contains("\\(y=x^2\\)"));
        assertEquals(revision, store.artifactRevision(store.read(FILE_ID, source, info.getTextContent()).orElseThrow()));

        var saved = (Block) review("published", revision, "p1-mixed", "confirm", mixed, "markdown").get("block");
        assertEquals("p1-mixed", saved.id());
        assertEquals("markdown", saved.type());
        assertEquals("Original transcription", saved.rawText());
        assertEquals(1, saved.page());
        assertArrayEquals(new double[]{10, 40, 70, 60}, saved.rect());
        assertEquals(preview, saved.markdown());
        assertTrue(saved.indexed());
        assertEquals(DocumentMarkdownWriter.projectForIndex(preview),
                info.getTextContent().substring(saved.start(), saved.end()));
        assertEquals(0L, reviewCount("published"));
    }

    @Test void mixedReviewRejectsInvalidLatexAndUntrustedMarkup() {
        for (String content : List.of("Text only", "Text\n\n$$\nx_{2\n$$", "Text with $x_{2$",
                "Text with \\(x_2", "Text with $x$ and another $unclosed",
                "Text with \\(\\href{https://example.org}{x}\\)",
                "![external][not-local]\n\n$$\nx^2\n$$",
                "<img src=\"https://example.org/p.png\">\n\n$$\nx^2\n$$",
                "`$x^2$`", "Text\n\n$$\nx^2\n$$\n\n```html\nsample")) {
            assertThrows(IllegalArgumentException.class, () -> DocumentBlockReview.preview(
                    new DocumentBlockReview.Draft("formula", 2, false, "markdown", content, null)), content);
        }
        assertTrue(DocumentBlockReview.hasInlineMath("A \\(a_1\\) and $b_2$"));
        assertFalse(DocumentBlockReview.hasInlineMath(DocumentMarkdownWriter.literalText("Literal \\(x\\) and $x$")));
    }

    @Test void candidateReviewKeepsTableGeometryAndSupportsCodeCorrectionsAndExclusions() throws Exception {
        String table = "<table><tr><th colspan=\"2\">Merged heading</th></tr></table>";
        publish(report(false));
        var candidate = report(false, block("p1-table", "table", table, "low_confidence", null, null),
                block("p1-formula", "formula", "", "non_text", "x=8", "needs_review"),
                block("p1-noisy", "para", "Spurious OCR", "garbled", null, null));
        store.savePendingScan(FILE_ID, source, candidate);
        assertThrows(IllegalArgumentException.class, () -> review("candidate", store.artifactRevision(candidate),
                "p1-table", "confirm", "| a | b |\n| x | y |", "table"));

        var accepted = review("candidate", store.artifactRevision(candidate), "p1-table", "confirm", null, null);
        assertEquals(table, ((Block) accepted.get("block")).markdown());
        var code = review("candidate", (String) accepted.get("artifactRevision"), "p1-formula", "confirm",
                "<?xml version=\"1.0\"?>", "code");
        assertEquals("code", ((Block) code.get("block")).type());
        assertTrue(((Block) code.get("block")).markdown().startsWith("```xml\n"));
        var excluded = review("candidate", (String) code.get("artifactRevision"), "p1-noisy", "exclude", null, null);
        assertEquals(DocumentBlockReview.EXCLUDED, ((Block) excluded.get("block")).quality());
        assertEquals("", ((Block) excluded.get("block")).markdown());
        assertEquals(0L, reviewCount("candidate"));
        var response = json.valueToTree(files.extractionForReview(FILE_ID));
        assertTrue(response.path("pendingUpgrade").asBoolean());
        assertEquals(excluded.get("artifactRevision"), response.path("scanCandidate").path("artifactRevision").asText());
        assertTrue(response.path("scanCandidate").path("pages").isArray());
        assertFalse(info.getTextContent().contains("Merged heading"));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void keepsVerifiedOriginalPixelsWithoutIndexingPlaceholderText() throws Exception {
        var original = report(false, block("p1-figure", "figure", "", "failed", null, null));
        publish(original);
        assertThrows(IllegalArgumentException.class, () -> review("published", store.artifactRevision(original),
                "p1-figure", "confirm", null, null));
        var result = review("published", store.artifactRevision(original), "p1-figure", "keep-image", null, null);
        var saved = (Block) result.get("block");
        assertEquals(DocumentBlockReview.ORIGINAL, saved.quality());
        assertFalse(saved.indexed());
        assertTrue(saved.markdown().contains(saved.src()));
        var response = json.valueToTree(files.extractionForReview(FILE_ID));
        assertEquals(saved.src(), response.path("assets").get(0).path("name").asText());
        assertEquals(0L, reviewCount("published"));
        assertEquals(original.text(), info.getTextContent());
    }

    @Test void insertsTheDisplayedManualFormulaCropWithoutChangingPublishedText() throws Exception {
        var published = report(false);
        publish(published);
        String id = "p1-formula";
        var candidate = report(false, block(id, "formula", "Misrecognized formula", "non_text", "x=8", "needs_review"));
        store.savePendingScan(FILE_ID, source, candidate);
        String revision = store.artifactRevision(candidate);
        var before = files.extractionBlockCrop(FILE_ID, 1, id, sourceRevision, "candidate", revision, true);
        assertNotNull(before.revision());

        var selected = new double[]{15, 41, 68, 58};
        files.saveFormulaCropRegion(FILE_ID, new FileStorageService.FormulaCropRequest(
                "candidate", sourceRevision, revision, 1, id, selected));
        var preview = files.extractionBlockCrop(FILE_ID, 1, id, sourceRevision, "candidate", revision, true);
        assertTrue(preview.manual());
        assertFalse(preview.possibleClipping());
        assertNotEquals(before.revision(), preview.revision());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.reviewExtractionBlock(FILE_ID,
                new FileStorageService.BlockReview("candidate", sourceRevision, revision, 1, id,
                        "insert-image", null, null, null, before.revision())));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(FILE_ID, source).orElseThrow()));

        var result = files.reviewExtractionBlock(FILE_ID, new FileStorageService.BlockReview(
                "candidate", sourceRevision, revision, 1, id, "insert-image", null, null, null, preview.revision()));
        var image = (Block) result.get("block");
        var saved = store.readPendingScan(FILE_ID, source).orElseThrow();
        assertEquals("figure", image.type());
        assertEquals(DocumentBlockReview.ORIGINAL, image.quality());
        assertFalse(image.indexed());
        assertNull(image.latex());
        assertArrayEquals(selected, image.rect());
        assertTrue(image.markdown().contains(image.src()));
        assertEquals(image.markdown(), saved.markdown().substring(image.markdownStart(), image.markdownEnd()));
        assertArrayEquals(preview.png(), store.asset(FILE_ID, source, saved, image.src().substring(7, 71)));
        assertEquals(published.text(), saved.text());
        assertEquals(published.text(), info.getTextContent());
        assertEquals(0L, reviewCount("candidate"));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void insertsAnExactCodeCropAndCompletesAPictureOnlyOcrPage() throws Exception {
        String id = "p1-code";
        var code = block(id, "code", "Unverified source code", "low_confidence", null, null);
        var candidate = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision,
                STRUCTURED_PIPELINE_VERSION, List.of(new Page(1, 120, 160, "pt", "ocr", List.of(code))),
                new QualityReport(1, 1, 1, 1, .40, List.of(), false, true)));
        store.savePendingScan(FILE_ID, source, candidate);
        String revision = store.artifactRevision(candidate);
        var preview = files.extractionBlockCrop(FILE_ID, 1, id, sourceRevision, "candidate", revision, true);
        var padded = files.extractionBlockCrop(FILE_ID, 1, id, sourceRevision, "candidate", revision);
        assertTrue(ImageIO.read(new ByteArrayInputStream(preview.png())).getWidth()
                < ImageIO.read(new ByteArrayInputStream(padded.png())).getWidth());
        assertEquals(0, candidate.completedPages());

        var result = review("candidate", revision, id, "insert-image", null, null);
        var image = (Block) result.get("block");
        var saved = store.readPendingScan(FILE_ID, source).orElseThrow();
        assertArrayEquals(code.rect(), image.rect());
        assertArrayEquals(preview.png(), store.asset(FILE_ID, source, saved, image.src().substring(7, 71)));
        assertEquals("", saved.text());
        assertFalse(saved.markdown().contains(code.cleanText()));
        assertEquals(1, saved.completedPages());
    }

    @Test void anIncompleteCoverageMarkerCannotBeConfirmedOrExcluded() throws Exception {
        var original = report(true, block("p1-truncated", "markdown", "Incomplete OCR", "deepseek_ocr_truncated", null, null));
        store.savePendingScan(FILE_ID, source, original);
        for (String action : List.of("confirm", "exclude", "keep-image", "insert-image")) {
            assertThrows(IllegalArgumentException.class, () -> review("candidate", store.artifactRevision(original),
                    "p1-truncated", action, "Replacement", "text"));
        }
        assertEquals(0, store.readPendingScan(FILE_ID, source).orElseThrow().completedPages());
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    @Test void aPinnedBatchOnlyAppliesAgreedProseAndSavesOnce() throws Exception {
        var original = report(false, block("confirmed", "para", "这是合成核对文档。", "low_confidence", null, null),
                block("corrected", "heading", "这是合成核对文件。", "low_confidence", null, null),
                block("disagreed", "para", "这句话暂时保留。", "low_confidence", null, null),
                block("figure", "figure", "图内说明待核对。", "low_confidence", null, null),
                block("formula", "formula", "这不是普通段落。", "low_confidence", "x=8", "needs_review"));
        publish(original);
        store.savePendingScan(FILE_ID, source, original);
        var revision = store.artifactRevision(original);
        var evidence = List.of(paired("confirmed", "confirm", "这是合成核对文档。", "这是合成核对文档。"),
                paired("corrected", "correct", "这是合成核对文档。", "这是合成核对文档。"),
                paired("disagreed", "confirm", "这句话暂时保留。", "这句话无法肯定。"),
                paired("figure", "confirm", "图内说明待核对。", "图内说明待核对。"),
                paired("formula", "confirm", "这不是普通段落。", "这不是普通段落。"));

        var result = batch("published", revision, evidence);
        assertEquals(1L, result.get("confirmed"));
        assertEquals(1L, result.get("corrected"));
        assertEquals(1L, result.get("held"));
        assertEquals(2L, result.get("ineligible"));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        assertEquals(result.get("artifactRevision"), store.artifactRevision(saved));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(FILE_ID, source).orElseThrow()));
        var blocks = saved.pages().getFirst().blocks();
        assertTrue(blocks.get(1).indexed());
        assertTrue(blocks.get(2).indexed());
        assertEquals("heading", blocks.get(2).type());
        assertEquals("这是合成核对文件。", blocks.get(2).rawText());
        assertEquals("这是合成核对文档。", blocks.get(2).cleanText());
        assertEquals("已多模态核对", blocks.get(2).latexMessage());
        assertArrayEquals(new double[]{10, 40, 70, 60}, blocks.get(2).rect());
        for (int index = 3; index < blocks.size(); index++) assertFalse(blocks.get(index).indexed());
        assertThrows(IllegalStateException.class, () -> batch("published", revision, evidence));
        verify(mapper, times(1)).updateById(any(FileInfo.class));
        verify(events, times(1)).publishEvent(any(KnowledgeChangedEvent.class));
    }

    @Test void malformedOrUncertainResponsesDoNotRewriteTheSavedReport() throws Exception {
        var original = report(false, block("held", "para", "这是保留核对状态。", "low_confidence", null, null));
        publish(original);
        var revision = store.artifactRevision(original);
        var malformed = new FileStorageService.BatchReviewEvidence(1, "held", "Invalid result", null);
        var response = batch("published", revision, List.of(malformed));
        assertEquals(1L, response.get("held"));
        assertEquals(revision, response.get("artifactRevision"));
        assertEquals(revision, store.artifactRevision(store.read(FILE_ID, source, info.getTextContent()).orElseThrow()));
        assertThrows(IllegalArgumentException.class, () -> batch("published", revision, List.of(malformed, malformed)));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void savedOcrNoiseReviewUsesOriginalCropsAndKeepsUncertainTextForReview() throws Exception {
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 6);
                content.newLineAtOffset(10, 147);
                content.showText("Existing verified text");
                content.newLineAtOffset(0, -70);
                content.showText("Read this label");
                content.endText();
            }
            pdf.save(source.toFile());
        }
        byte[] originalPdf = Files.readAllBytes(source);
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(originalPdf));
        var obvious = decorativeFragment("blank-crop", "zzQ xX oo7", new double[]{10, 40, 70, 60}, null);
        var uncertain = decorativeFragment("label-crop", "Uncertain label", new double[]{8, 73, 75, 91}, null);
        var original = report(false, obvious, uncertain);
        publish(original);
        store.savePendingScan(FILE_ID, source, original);
        String revision = store.artifactRevision(original);
        var cropSeeds = new ArrayList<String>();
        when(decorativeClient.classifyOcrNoise(any(byte[].class), anyString(), any(Duration.class))).thenAnswer(call -> {
            byte[] png = call.getArgument(0);
            String seed = call.getArgument(1);
            var crop = ImageIO.read(new ByteArrayInputStream(png));
            assertNotNull(crop, "the classifier must receive readable PNG evidence");
            assertTrue(crop.getWidth() > 0 && crop.getHeight() > 0);
            crop.flush();
            cropSeeds.add(seed);
            return switch (seed) {
                case "zzQ xX oo7" -> """
                        {"decision":"exclude_noise","certainty":"high","hasMeaningfulContent":false,"evidence":"blank_or_scan_artifact"}
                        """;
                case "Uncertain label" -> """
                        {"decision":"keep","certainty":"low","hasMeaningfulContent":true,"evidence":"unclear"}
                        """;
                default -> throw new AssertionError("unexpected OCR candidate");
            };
        });

        var request = new FileStorageService.OcrNoiseReviewRequest("published", sourceRevision, revision);
        var result = files.reviewSavedOcrNoise(FILE_ID, request);
        assertEquals(List.of(obvious.rawText(), uncertain.rawText()), cropSeeds);
        assertEquals(2, result.get("checked"));
        assertEquals(1, result.get("excluded"));
        assertEquals(1, result.get("held"));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        assertEquals(DocumentBlockReview.EXCLUDED, blocks.get(1).quality());
        assertEquals("已由 AI 对照原文排除 OCR 噪声", blocks.get(1).latexMessage());
        assertEquals(obvious.rawText(), blocks.get(1).rawText());
        assertArrayEquals(obvious.rect(), blocks.get(1).rect());
        assertFalse(saved.markdown().contains(obvious.rawText()));
        assertEquals("low_confidence", blocks.get(2).quality());
        assertTrue(saved.markdown().contains(uncertain.rawText()));
        assertEquals(1L, reviewCount("published"));
        assertEquals(original.text(), saved.text());
        assertEquals(original.completedPages(), saved.completedPages());
        assertEquals(result.get("artifactRevision"), store.artifactRevision(saved));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(FILE_ID, source).orElseThrow()));
        assertArrayEquals(originalPdf, Files.readAllBytes(source));
        assertThrows(IllegalStateException.class, () -> files.reviewSavedOcrNoise(FILE_ID, request));
        verify(decorativeClient, times(2)).classifyOcrNoise(any(byte[].class), anyString(), any(Duration.class));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(textService, events);
    }

    private static final String DECORATIVE = """
            {"role":"decoration","kind":"word_cloud","certainty":"high","hasMeaningfulContent":false}
            """;

    @Test void decorativeReviewOnlyResolvesContainedOcrInThePinnedPublishedVersion() throws Exception {
        var figure = decorativeFigure("cover-art", new double[]{5, 35, 80, 100}, decorativeAsset(), null);
        var original = report(false,
                decorativeFragment("near-right-edge", "错字", new double[]{15, 40, 80.125, 60}, null), figure,
                decorativeFragment("inner", "6T", new double[]{7, 70, 70, 80}, null),
                decorativeFragment("outside", new double[]{64, 40, 90, 60}, null),
                decorativeFragment("low-coverage", new double[]{79, 70, 80.20, 80}, null),
                decorativeFragment("human", new double[]{7, 60, 70, 65}, DocumentBlockReview.CONFIRMED),
                block("code", "code", "class Example {}", "low_confidence", null, null),
                block("formula", "formula", "x=1", "low_confidence", "x=1", "needs_review"),
                block("table", "table", "| a |\n| --- |\n| 1 |", "low_confidence", null, null),
                block("caption", "caption", "Keep this caption", "low_confidence", null, null));
        publish(original);
        store.savePendingScan(FILE_ID, source, original);
        String revision = store.artifactRevision(original);
        long originalReviewCount = reviewCount("published");

        var result = decorative("published", revision, "cover-art", DECORATIVE);
        assertEquals(2, result.get("resolved"));
        var saved = store.read(FILE_ID, source, info.getTextContent()).orElseThrow();
        assertEquals(original.text(), saved.text());
        assertEquals(original.report(), saved.report());
        assertEquals(revision, store.artifactRevision(store.readPendingScan(FILE_ID, source).orElseThrow()));
        assertEquals(result.get("artifactRevision"), store.artifactRevision(saved));
        assertEquals(originalReviewCount - 2, reviewCount("published"));
        assertFalse(saved.markdown().contains("错字"));
        assertFalse(saved.markdown().contains("6T"));
        assertTrue(saved.markdown().contains("mark outside"));
        var blocks = saved.pages().getFirst().blocks();
        var resolved = blocks.get(1);
        assertEquals(DocumentDecorativeReview.QUALITY, resolved.quality());
        assertEquals("错字", resolved.rawText());
        assertEquals("错字", resolved.cleanText());
        assertArrayEquals(new double[]{15, 40, 80.125, 60}, resolved.rect());
        assertFalse(resolved.indexed());
        assertEquals(-1, resolved.markdownStart());
        assertTrue(DocumentBlockReview.isResolved(resolved));
        assertFalse(DocumentBlockReview.hasManualDecision(resolved));
        assertEquals(figure.src(), DocumentDecorativeReview.previousDecision(resolved).asset());
        assertEquals("word_cloud", DocumentDecorativeReview.decorativeKind(DocumentDecorativeReview.previousDecision(resolved).response()));
        var preservedImage = blocks.get(2);
        assertTrue(preservedImage.indexed());
        assertEquals(figure.src(), preservedImage.src());
        assertEquals(original.pages().getFirst().blocks().get(2).start(), preservedImage.start());
        assertEquals(preservedImage.markdown(), saved.markdown().substring(preservedImage.markdownStart(), preservedImage.markdownEnd()));
        for (int index = 4; index < blocks.size(); index++) assertEquals("low_confidence", blocks.get(index).quality());
        assertThrows(IllegalStateException.class, () -> decorative("published", revision, "cover-art", DECORATIVE));
        assertEquals(0, decorative("published", store.artifactRevision(saved), "cover-art", DECORATIVE).get("resolved"));
        verify(decorativeClient, times(1)).classify(any(byte[].class), any(Duration.class));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void decorativeReviewHoldsUncertainAndNonVisualEvidenceAndUpdatesOnlyTheCandidate() throws Exception {
        String sourceAsset = decorativeAsset();
        var eligible = decorativeFigure("logo", new double[]{5, 35, 80, 55}, sourceAsset, null);
        var ambiguous = decorativeFigure("same-area-a", new double[]{5, 60, 80, 80}, sourceAsset, null);
        var secondOwner = decorativeFigure("same-area-b", new double[]{5, 60, 80, 80}, sourceAsset, null);
        var missing = decorativeFigure("missing", new double[]{5, 85, 80, 105}, "assets/" + "a".repeat(64) + ".png", null);
        var question = decorativeFigure("question", new double[]{5, 110, 80, 130}, sourceAsset, "请回答图中问题");
        var original = report(false, eligible, ambiguous, secondOwner, missing, question,
                decorativeFragment("logo-ocr", new double[]{6, 40, 70, 50}, null),
                decorativeFragment("ambiguous-ocr", new double[]{6, 66, 70, 70}, null),
                decorativeFragment("missing-ocr", new double[]{6, 90, 70, 100}, null),
                decorativeFragment("question-ocr", new double[]{6, 115, 70, 120}, null));
        publish(original);
        store.savePendingScan(FILE_ID, source, original);
        String revision = store.artifactRevision(original);
        for (String response : List.of(DECORATIVE.replace("\"high\"", "\"low\""),
                DECORATIVE.replace("false", "true"), DECORATIVE.replace("false", "\"false\""),
                DECORATIVE.replace("\"role\"", "\"role\":\"decoration\",\"role\""),
                DECORATIVE + "{}", "```json\n" + DECORATIVE + "```")) {
            var held = decorative("candidate", revision, "logo", response);
            assertEquals(0, held.get("resolved"));
            assertEquals(revision, held.get("artifactRevision"));
            assertEquals("held", json.valueToTree(held).path("items").get(0).path("status").asText());
        }
        for (String figure : List.of("same-area-a", "same-area-b", "missing", "question")) {
            var ineligible = decorative("candidate", revision, figure, DECORATIVE);
            assertEquals(0, ineligible.get("resolved"));
            assertEquals("ineligible", json.valueToTree(ineligible).path("items").get(0).path("status").asText());
        }
        assertEquals(1, decorative("candidate", revision, "logo", DECORATIVE).get("resolved"));
        assertEquals(revision, store.artifactRevision(store.read(FILE_ID, source, info.getTextContent()).orElseThrow()));
        var candidate = store.readPendingScan(FILE_ID, source).orElseThrow();
        assertTrue(candidate.markdown().contains("mark ambiguous-ocr"));
        assertTrue(candidate.markdown().contains("mark missing-ocr"));
        assertTrue(candidate.markdown().contains("mark question-ocr"));
        assertFalse(candidate.markdown().contains("mark logo-ocr"));
        assertEquals(original.text(), candidate.text());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void originalFigureResolvesOnlyTheSmallCloseGlyphOutsideOfMathAndOtherStructuredContent() throws Exception {
        String asset = decorativeAsset();
        var figure = decorativeFigure("dialog-screenshot", new double[]{10, 35, 110, 95}, asset, null);
        var formula = new Block("formula", "formula", "", "", 1, new double[]{100, 48, 108, 52},
                120, 160, null, "non_text", false, -1, -1, 0, null, "3\\times 4", "needs_review", "待核对");
        var caption = new Block("caption", "caption", "×", "×", 1, new double[]{102, 41, 106, 45},
                120, 160, .42, "low_confidence", false, -1, -1);
        var code = new Block("code", "code", "×", "×", 1, new double[]{80, 46, 84, 50},
                120, 160, .42, "low_confidence", false, -1, -1);
        for (String glyph : List.of("×", "✕", "✖")) {
            var close = decorativeFragment("close", glyph, new double[]{91, 41, 95, 45}, null);
            var original = report(false, figure, close, formula, caption, code,
                    decorativeFragment("formula-overlap", "×", new double[]{103, 49, 107, 52}, null),
                    decorativeFragment("numeric-expression", "3 × 4", new double[]{81, 39, 89, 43}, null),
                    decorativeFragment("centered", "×", new double[]{57, 63, 61, 67}, null),
                    decorativeFragment("outside", "×", new double[]{111, 42, 115, 46}, null),
                    decorativeFragment("oversize", "×", new double[]{91, 67, 100, 80}, null));

            var applied = DocumentDecorativeReview.retainInOriginalImages(original, "pdf", block -> asset.equals(block.src()));
            assertEquals(1, applied.resolved(), glyph);
            var saved = applied.extraction();
            assertEquals(original.text(), saved.text());
            assertEquals(original.report(), saved.report());
            var blocks = saved.pages().getFirst().blocks();
            var retained = blocks.get(1);
            assertEquals(asset, retained.src());
            assertEquals(original.pages().getFirst().blocks().get(1).start(), retained.start());
            var resolved = blocks.get(2);
            assertEquals(DocumentDecorativeReview.ORIGINAL_IMAGE_FRAGMENT, resolved.quality());
            assertEquals(glyph, resolved.rawText());
            assertArrayEquals(close.rect(), resolved.rect());
            assertEquals(-1, resolved.markdownStart());
            assertFalse(resolved.indexed());
            for (var remaining : blocks.subList(3, blocks.size())) {
                assertFalse(DocumentBlockReview.isResolved(remaining), remaining.id());
                assertEquals(remaining.markdown(), saved.markdown().substring(remaining.markdownStart(), remaining.markdownEnd()));
            }
        }
        verifyNoInteractions(decorativeClient);
    }

    @Test void originalFigureHoldsCloseGlyphWhenTheOwnerIsAmbiguousOrTheAssetIsUnverified() throws Exception {
        String asset = decorativeAsset();
        var first = decorativeFigure("first-image", new double[]{10, 35, 110, 95}, asset, null);
        var second = decorativeFigure("other-image", new double[]{15, 37, 108, 93}, asset, null);
        var close = decorativeFragment("close", "×", new double[]{91, 41, 95, 45}, null);
        var ambiguous = report(false, first, second, close);
        var unverified = report(false, first, close);
        assertSame(ambiguous, DocumentDecorativeReview.retainInOriginalImages(ambiguous, "pdf", block -> true).extraction());
        assertSame(unverified, DocumentDecorativeReview.retainInOriginalImages(unverified, "pdf", block -> false).extraction());
        verifyNoInteractions(decorativeClient);
    }

    @Test void onlyVerifiedWordCloudsCanResolveAnExactSingleDigit() throws Exception {
        String asset = decorativeAsset();
        var figure = decorativeFigure("cloud", new double[]{10, 35, 110, 95}, asset, null);
        var caption = new Block("caption", "caption", "Synthetic caption", "Synthetic caption", 1, new double[]{45, 54, 80, 60},
                120, 160, .42, "low_confidence", false, -1, -1);
        var mismatch = new Block("mismatch", "para", "5", "6", 1, new double[]{11, 49, 19, 54},
                120, 160, .42, "low_confidence", false, -1, -1);
        var inImageText = new Block("in-image", "para", "Synthetic rotated keyword", "Synthetic rotated keyword", 1,
                new double[]{27, 60, 33, 73}, 120, 160, .98, "accepted", true, -1, -1);
        var surroundingText = new Block("outside-text", "para", "Synthetic outside text", "Synthetic outside text", 1,
                new double[]{103, 45, 117, 54}, 120, 160, .98, "accepted", true, -1, -1);
        var original = report(false, figure, caption, mismatch,
                decorativeFragment("digit", "６", new double[]{25, 62, 29, 69}, null),
                inImageText, surroundingText,
                decorativeFragment("two-digits", "66", new double[]{35, 64, 42, 69}, null),
                decorativeFragment("near-boundary", "6", new double[]{80, 80, 110.125, 85}, null),
                decorativeFragment("caption-digit", "6", new double[]{49, 55, 52, 59}, null),
                decorativeFragment("outside-text-overlap", "6", new double[]{104, 46, 108, 52}, null),
                decorativeFragment("legacy-prose", "Synthetic cloud text", new double[]{15, 76, 65, 85}, null));
        java.util.function.Predicate<Block> verified = block -> asset.equals(block.src());
        var candidates = DocumentDecorativeReview.singleDigitCandidates(original, "pdf", verified);
        assertEquals(List.of("cloud"), candidates.stream().map(value -> value.figure().id()).toList());
        assertTrue(DocumentDecorativeReview.singleDigitCandidates(original, "pdf", block -> false).isEmpty());
        assertEquals(0, DocumentDecorativeReview.applySingleDigits(original, "pdf", verified,
                List.of(new DocumentDecorativeReview.Evidence(1, "cloud", DECORATIVE.replace("word_cloud", "logo")))).resolved());
        assertEquals(0, DocumentDecorativeReview.applySingleDigits(original, "pdf", verified,
                List.of(new DocumentDecorativeReview.Evidence(1, "cloud", DECORATIVE.replace("word_cloud", "cover_design")))).resolved());

        var resolved = DocumentDecorativeReview.applySingleDigits(original, "pdf", verified,
                List.of(new DocumentDecorativeReview.Evidence(1, "cloud", DECORATIVE)));
        assertEquals(1, resolved.resolved());
        assertEquals(original.text(), resolved.extraction().text());
        assertEquals(original.report(), resolved.extraction().report());
        var blocks = resolved.extraction().pages().getFirst().blocks();
        var digit = blocks.get(4);
        assertEquals("６", digit.rawText());
        assertEquals(DocumentDecorativeReview.QUALITY, digit.quality());
        assertEquals(-1, digit.markdownStart());
        for (var block : blocks.subList(7, blocks.size())) assertEquals("low_confidence", block.quality(), block.id());
        assertTrue(blocks.get(5).indexed());
        assertTrue(blocks.get(6).indexed());
        assertEquals("low_confidence", blocks.get(3).quality());
        assertEquals(1, DocumentDecorativeReview.apply(original, "pdf", verified,
                List.of(new DocumentDecorativeReview.Evidence(1, "cloud", DECORATIVE.replace("word_cloud", "logo")))).resolved());
        assertEquals("low_confidence", DocumentDecorativeReview.retainInOriginalImages(original, "pdf", verified)
                .extraction().pages().getFirst().blocks().get(4).quality());
        verifyNoInteractions(decorativeClient);
    }

    @Test void discardingVerifiedScanArtifactsKeepsOtherBlocksAndAcceptedOffsets() {
        var original = report(false, block("verified-strip", "heading", "Synthetic false heading", "low_confidence", null, null),
                block("other-heading", "heading", "Synthetic unverified heading", "low_confidence", null, null),
                block("paragraph", "para", "Synthetic paragraph", "low_confidence", null, null));
        var before = original.pages().getFirst().blocks();
        var saved = DocumentDecorativeReview.discardScanArtifacts(original, java.util.Set.of(before.get(1), before.get(3)));
        var after = saved.pages().getFirst().blocks();
        assertEquals(original.text(), saved.text());
        assertEquals(before.getFirst().start(), after.getFirst().start());
        assertEquals(DocumentDecorativeReview.SCAN_ARTIFACT, after.get(1).quality());
        assertEquals("原文区域无可辨认字符", after.get(1).latexMessage());
        assertEquals("Synthetic false heading", after.get(1).rawText());
        assertEquals(-1, after.get(1).markdownStart());
        for (int i = 2; i < after.size(); i++) {
            var held = after.get(i);
            assertEquals(before.get(i).quality(), held.quality());
            assertEquals(held.markdown(), saved.markdown().substring(held.markdownStart(), held.markdownEnd()));
        }
    }

    private Map<String, Object> decorative(String version, String revision, String figure, String response) {
        when(decorativeClient.classify(any(byte[].class), any(Duration.class))).thenReturn(response);
        return files.reviewDecorativeFigures(FILE_ID, new FileStorageService.DecorativeFigureReview(version,
                sourceRevision, revision, List.of(new FileStorageService.DecorativeFigureSelection(1, figure))));
    }

    private String decorativeAsset() throws Exception {
        try (var pdf = org.apache.pdfbox.Loader.loadPDF(source.toFile())) {
            return new DocumentMediaAssets(FILE_ID, source).save(DocumentMediaAssets.pdfPng(pdf, 1, new double[]{0, 0, 40, 40})).src();
        }
    }

    private Block decorativeFigure(String id, double[] rect, String src, String question) {
        return new Block(id, "figure", "Synthetic image", "Synthetic image", 1, rect, 120, 160, .98,
                "recognized", true, -1, -1, 0, src, null, null, null, null, -1, -1,
                new Presentation(null, "block", null, null, null, null, question));
    }

    private Block decorativeFragment(String id, double[] rect, String message) {
        return decorativeFragment(id, "mark " + id, rect, message);
    }

    private Block decorativeFragment(String id, String text, double[] rect, String message) {
        return new Block(id, "para", text, text, 1, rect, 120, 160, .42, "low_confidence",
                false, -1, -1, 0, null, null, null, message);
    }

    private FileStorageService.BatchReviewEvidence paired(String id, String action, String text, String blind) throws Exception {
        return new FileStorageService.BatchReviewEvidence(1, id, json.writeValueAsString(Map.of(
                "action", action, "certainty", "high", "sourceComplete", true, "text", text)), json.writeValueAsString(Map.of(
                "certainty", "high", "sourceComplete", true, "text", blind)));
    }

    private Map<String, Object> batch(String version, String revision, List<FileStorageService.BatchReviewEvidence> evidence) {
        return files.reviewExtractionBatch(FILE_ID, new FileStorageService.BatchBlockReview(version, sourceRevision, revision, evidence));
    }

    private Map<String, Object> review(String version, String revision, String blockId, String action, String content, String type) {
        return files.reviewExtractionBlock(FILE_ID, new FileStorageService.BlockReview(version, sourceRevision,
                revision, 1, blockId, action, content, type, "code".equals(type) ? "xml" : null));
    }

    private long reviewCount(String version) {
        return ((Number) ((Map<?, ?>) files.markdownOf(FILE_ID, version, null, null).get("reviewSummary")).get("total")).longValue();
    }

    private void publish(Extraction extraction) throws Exception {
        store.save(FILE_ID, source, extraction);
        info.setTextContent(extraction.text());
    }

    private Extraction report(boolean truncated, Block... candidates) {
        var blocks = new ArrayList<Block>();
        blocks.add(new Block("p1-native", "para", "Existing verified text", "Existing verified text", 1,
                new double[]{5, 5, 60, 30}, 120, 160, .99, "accepted", true, -1, -1));
        blocks.addAll(List.of(candidates));
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision,
                truncated ? DEEPSEEK_OCR_PIPELINE_VERSION : STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", truncated ? DEEPSEEK_OCR_METHOD : "ocr", blocks)),
                new QualityReport(1, 1, 1, 0, .80, List.of(), truncated, true)));
    }

    private Block block(String id, String type, String text, String quality, String latex, String latexStatus) {
        return new Block(id, type, text, text, 1, new double[]{10, 40, 70, 60}, 120, 160, .4, quality, false,
                -1, -1, 2, null, latex, latexStatus, null);
    }
}
