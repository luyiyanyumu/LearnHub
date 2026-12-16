package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.common.GlobalExceptionHandler;
import org.dyh.learnhub.common.KnowledgeChangedEvent;
import org.dyh.learnhub.controller.DocumentExtractionController;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DocumentMarkdownVersionTest {
    @TempDir Path work;
    String priorDirectory, sourceRevision;
    Path source;
    FileInfo info;
    FileInfoMapper mapper;
    ApplicationEventPublisher events;
    FileStorageService files;
    DocumentExtractionStore store = new DocumentExtractionStore();

    @BeforeEach void setup() throws Exception {
        priorDirectory=System.getProperty("user.dir"); System.setProperty("user.dir",work.toString());
        source=Files.createDirectories(work.resolve("uploads")).resolve("synthetic.pdf");
        Files.writeString(source,"Synthetic unchanged source for markdown version review");
        sourceRevision=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info=new FileInfo(); info.setId(93L); info.setExt("pdf"); info.setStoreName("synthetic.pdf");
        info.setOriginName("Synthetic document"); info.setSize(Files.size(source)); info.setTextStatus("ok");
        mapper=mock(FileInfoMapper.class); when(mapper.selectById(93L)).thenReturn(info);
        events=mock(ApplicationEventPublisher.class);
        files=new FileStorageService(mapper,null,mock(DocumentTextService.class),null,null,null,events,null,null,null);
    }

    @AfterEach void restore() { System.setProperty("user.dir",priorDirectory); }

    private Extraction extraction(String label,String pipeline,String image,boolean formula) {
        var blocks=new ArrayList<Block>();
        blocks.add(new Block("p1-text","heading",label,label,1,new double[]{10,10,100,30},120,160,.99,"accepted",true,-1,-1));
        if (image!=null) blocks.add(new Block("p1-image","figure","","",1,new double[]{10,35,100,70},120,160,null,
                "non_text",false,-1,-1,0,image,null,null,null));
        if (formula) blocks.add(new Block("p1-formula","formula","","",1,new double[]{10,80,100,100},120,160,.5,
                "non_text",false,-1,-1,0,null,"x=8","needs_review","待核对"));
        return DocumentMarkdownWriter.render(new Extraction("ok","",0,null,sourceRevision,pipeline,
                List.of(new Page(1,120,160,"pt",STRUCTURED_PIPELINE_VERSION.equals(pipeline)?"ocr":"text",blocks)),
                new QualityReport(1,1,0,0,.99,List.of(),false,false)));
    }

    private void publish(Extraction value) throws Exception {
        store.save(93L,source,value); info.setTextContent(value.text()); info.setTextChars(value.chars());
    }

    @Test void confirmationPreflightAllowsConcurrentSaveAndDiscardsTheOldPreview() throws Exception {
        var draft = extraction("Synthetic formula report", STRUCTURED_PIPELINE_VERSION, null, true);
        store.savePendingScan(93L, source, draft);
        String revision = store.artifactRevision(draft);
        var blocks = List.of(new FileStorageService.BlockRecognitionRef(1, "p1-formula"));
        var check = new FileStorageService.SelectedConfirmations("candidate", sourceRevision, revision, blocks, null, true);
        var save = new FileStorageService.SelectedConfirmations("candidate", sourceRevision, revision, blocks, null, false);
        var item = new DocumentBlockRecognitionJobs.Item(1, "p1-formula",
                new DocumentBlockRecognition.Preview("x=18", "formula", "vision"), null);
        var readingCandidate = new CountDownLatch(1);
        var resumePreflight = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var preview = worker.submit(() -> files.confirmSelected(93L, check, (target, required) -> {
                readingCandidate.countDown();
                try {
                    if (!resumePreflight.await(10, TimeUnit.SECONDS)) throw new AssertionError("Preflight was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return item;
            }));
            try {
                assertTrue(readingCandidate.await(10, TimeUnit.SECONDS));
                var updated = files.confirmSelected(93L, save, (target, required) -> item);
                assertEquals(1, updated.confirmed());
                assertNotEquals(revision, updated.artifactRevision());
            } finally {
                resumePreflight.countDown();
            }
            var rejectedPreview = assertThrows(ExecutionException.class, () -> preview.get(10, TimeUnit.SECONDS));
            assertInstanceOf(FileStorageService.BlockRecognitionRevisionChanged.class, rejectedPreview.getCause());
        }
    }

    @Test void scanResetClearsPublishedDraftHistoryAndRecognitionButKeepsOriginalReaderAndOtherFiles() throws Exception {
        var chunks = mock(org.dyh.learnhub.mapper.KbChunkMapper.class);
        files = new FileStorageService(mapper, null, null, null, null, null, events, null, chunks, null);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        String original = Files.readString(source);
        Path directory = source.getParent().resolve(".derived/93");
        publish(extraction("Synthetic old text", STRUCTURED_PIPELINE_VERSION, image(Color.WHITE), false));
        store.savePendingScan(93L, source, extraction("Synthetic pending", STRUCTURED_PIPELINE_VERSION, null, true));
        Files.writeString(Files.createDirectories(directory.resolve("translate")).resolve("keep.json"), "translation");
        Files.writeString(Files.createDirectories(directory.resolve("block-recognition")).resolve("status.json"), "old OCR");
        Files.writeString(Files.createDirectories(directory.resolve("formula-crops")).resolve("box.json"), "old crop");
        Files.writeString(directory.resolve("history-" + "a".repeat(64) + ".json"), "old history");
        Files.writeString(directory.resolve("paused-extraction.json"), "old checkpoint");
        Path neighbor = Files.createDirectories(directory.resolveSibling("94")).resolve("ingestion.json");
        Files.writeString(neighbor, "unrelated scan");
        String previous = json.valueToTree(files.extractionForReview(93L)).path("resetRevision").asText();
        store.savePendingScan(93L, source, extraction("Another pending version", STRUCTURED_PIPELINE_VERSION, null, true));
        assertThrows(IllegalStateException.class, () -> files.resetScanResults(93L, previous));
        verifyNoInteractions(chunks);
        assertTrue(store.readPendingScan(93L, source).isPresent());
        String latest = json.valueToTree(files.extractionForReview(93L)).path("resetRevision").asText();
        when(mapper.resetScanResults(93L)).thenAnswer(call -> {
            info.setTextStatus("not_processed");
            info.setTextContent(null);
            info.setTextChars(0);
            return 1;
        });
        assertEquals(Map.of("reset", true), files.resetScanResults(93L, latest));
        verify(chunks).deleteBySource("file", 93L);
        verify(events).publishEvent(any(KnowledgeChangedEvent.class));
        assertEquals(original, Files.readString(source));
        assertEquals("unrelated scan", Files.readString(neighbor));
        try (var entries = Files.list(directory)) {
            assertEquals(List.of("translate"), entries.map(path -> path.getFileName().toString()).toList());
        }
        var empty = json.valueToTree(files.extractionForReview(93L));
        assertEquals("not_processed", empty.path("status").asText());
        assertFalse(empty.hasNonNull("resetRevision"));
        assertFalse(empty.has("scanCandidate"));
        assertThrows(IllegalStateException.class, () -> files.resetScanResults(93L, latest));
        var newScan = extraction("Fresh synthetic scan", STRUCTURED_PIPELINE_VERSION, null, false);
        store.savePendingScan(93L, source, newScan);
        var fresh = json.valueToTree(files.markdownOf(93L, "candidate", null, null));
        assertFalse(fresh.path("publishedAvailable").asBoolean());
        assertFalse(fresh.path("retrievalReview").has("unpreservedFormulas"));
    }

    @Test void legacyTextAndCheckpointWithoutAReportCanBeResetAndFailedDatabaseWriteRestoresDisk() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        info.setTextContent("Synthetic pre-migration text");
        var legacy = json.valueToTree(files.extractionForReview(93L));
        assertTrue(legacy.path("resetRevision").asText().matches("[a-f0-9]{64}"));
        Files.writeString(source, "Synthetic original replaced since the dialog opened");
        assertThrows(IllegalStateException.class, () -> files.resetScanResults(93L, legacy.path("resetRevision").asText()));
        info.setTextContent(null);
        info.setTextStatus("pending");
        Path checkpoint = Files.createDirectories(source.getParent().resolve(".derived/93")).resolve("paused-extraction.json");
        Files.writeString(checkpoint, "Synthetic checkpoint");
        String revision = json.valueToTree(files.extractionForReview(93L)).path("resetRevision").asText();
        assertFalse(revision.isBlank());
        when(mapper.resetScanResults(93L)).thenThrow(new IllegalStateException("simulated database error"));
        assertThrows(IllegalStateException.class, () -> files.resetScanResults(93L, revision));
        assertEquals("Synthetic checkpoint", Files.readString(checkpoint));
        assertEquals(revision, json.valueToTree(files.extractionForReview(93L)).path("resetRevision").asText());
        verifyNoInteractions(events);
    }

    @Test void outerTransactionRollbackRestoresStagedReportEvenAfterServiceReturns() throws Exception {
        var chunks = mock(org.dyh.learnhub.mapper.KbChunkMapper.class);
        files = new FileStorageService(mapper, null, null, null, null, null, events, null, chunks, null);
        var current = extraction("Synthetic published report", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(current);
        var report = (FileStorageService.ReviewExtractionReport) files.extractionForReview(93L);
        when(mapper.resetScanResults(93L)).thenReturn(1);
        var originalPath = DocumentExtractionStore.reportPath(source, 93L, current.text());
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals(Map.of("reset", true), files.resetScanResults(93L, report.resetRevision()));
            assertFalse(Files.exists(originalPath));
        } finally {
            var hooks = org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            org.springframework.transaction.support.TransactionSynchronizationManager.clear();
            hooks.forEach(hook -> hook.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK));
        }
        assertTrue(Files.isRegularFile(originalPath));
        assertEquals(report.resetRevision(), ((FileStorageService.ReviewExtractionReport) files.extractionForReview(93L)).resetRevision());
    }

    private String image(Color color) throws Exception {
        var bitmap=new BufferedImage(20,20,BufferedImage.TYPE_INT_RGB);
        var graphics=bitmap.createGraphics(); graphics.setColor(color); graphics.fillRect(0,0,20,20); graphics.dispose();
        var out=new ByteArrayOutputStream(); ImageIO.write(bitmap,"png",out);
        return new DocumentMediaAssets(93L,source).save(out.toByteArray()).src();
    }

    private Map<String,byte[]> entries(byte[] bytes) throws Exception {
        Map<String,byte[]> result=new LinkedHashMap<>();
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8)) {
            for(var entry=zip.getNextEntry();entry!=null;entry=zip.getNextEntry()) result.put(entry.getName(),zip.readAllBytes());
        }
        return result;
    }

    @Test void latestPreviewAndBothExportsUseTheSameCandidateWithoutChangingPublishedEvidence() throws Exception {
        String oldImage=image(Color.BLUE), newImage=image(Color.GREEN);
        var old=extraction("Cedar old heading",PIPELINE_VERSION,oldImage,false);
        var candidate=extraction("Maple latest heading",STRUCTURED_PIPELINE_VERSION,newImage,true);
        publish(old); store.savePendingScan(93L,source,candidate);
        var shown=files.markdownOf(93L);
        assertEquals("candidate",shown.get("selectedVersion"));
        assertEquals(candidate.markdown(),shown.get("markdown"));
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.writeValueAsString(candidate.pages()),json.writeValueAsString(shown.get("pages")));
        assertEquals(old.text(),shown.get("indexedMarkdown"));
        assertEquals(1L,((Map<?,?>)shown.get("reviewSummary")).get("formulaCount"));
        assertEquals(false,((Map<?,?>)shown.get("retrievalReview")).get("canPublish"));
        var manifests=(List<DocumentExtractionStore.Asset>)shown.get("assets");
        assertEquals(List.of(newImage),manifests.stream().map(DocumentExtractionStore.Asset::name).toList());
        String artifact=(String)shown.get("artifactRevision");
        assertEquals(candidate.markdown(),new String(files.markdownBytes(93L,"candidate",sourceRevision,artifact),StandardCharsets.UTF_8));
        var zip=entries(files.markdownBundle(93L,"candidate",sourceRevision,artifact));
        assertEquals(candidate.markdown(),new String(zip.get("document.md"),StandardCharsets.UTF_8));
        assertTrue(zip.containsKey(newImage)); assertFalse(zip.containsKey(oldImage));
        var bundled=new com.fasterxml.jackson.databind.ObjectMapper().readValue(zip.get("locations.json"),Extraction.class);
        assertEquals(candidate.markdown(),bundled.markdown());
        assertEquals("Maple latest heading",bundled.pages().getFirst().blocks().getFirst().cleanText());
        assertEquals(old.markdown(),files.markdownOf(93L,"published",null,null).get("markdown"));
        assertEquals(old.text(),info.getTextContent());
        verify(mapper,never()).updateById(any(FileInfo.class)); verifyNoInteractions(events);
    }

    @Test void verifiedCodeRepairRebuildsOnlyTheSelectedVersionAndKeepsOriginalLocations() throws Exception {
        var original = extraction("Synthetic published heading", STRUCTURED_PIPELINE_VERSION, null, true);
        var candidate = extraction("Synthetic candidate heading", STRUCTURED_PIPELINE_VERSION, null, true);
        byte[] originalFile = Files.readAllBytes(source);
        publish(original);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(original);
        var corrected = new FileStorageService.FormulaCodeCorrection(1, "p1-formula", "x=8",
                "<?xml version=\"1.0\"?>", "xml");
        var missing = new FileStorageService.FormulaCodeCorrection(1, "missing", "", "return null;", "java");

        assertThrows(IllegalStateException.class, () -> files.correctFormulaCode(93L, "published", sourceRevision,
                revision, List.of(corrected, missing)));
        assertThrows(IllegalStateException.class, () -> files.correctFormulaCode(93L, "published", sourceRevision,
                "f".repeat(64), List.of(corrected)));
        assertEquals(original.markdown(), files.markdownOf(93L, "published", sourceRevision, revision).get("markdown"));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);

        var repaired = files.correctFormulaCode(93L, "published", sourceRevision, revision, List.of(corrected));
        assertEquals(1, repaired.get("corrected"));
        var saved = store.read(93L, source, info.getTextContent()).orElseThrow();
        var code = saved.pages().getFirst().blocks().getLast();
        assertEquals("code", code.type());
        assertEquals("p1-formula", code.id());
        assertArrayEquals(new double[]{10, 80, 100, 100}, code.rect());
        assertEquals(1, code.page());
        assertEquals("<?xml version=\"1.0\"?>", code.cleanText());
        assertEquals("```xml\n<?xml version=\"1.0\"?>\n```", code.markdown());
        assertEquals(code.markdown(), saved.markdown().substring(code.markdownStart(), code.markdownEnd()));
        assertEquals(code.markdown(), saved.text().substring(code.start(), code.end()));
        assertNull(code.latex());
        assertTrue(code.indexed());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.valueToTree(original.pages().getFirst().blocks().getFirst()),
                json.valueToTree(saved.pages().getFirst().blocks().getFirst()));
        assertEquals(candidate.markdown(), store.readPendingScan(93L, source).orElseThrow().markdown());
        assertArrayEquals(originalFile, Files.readAllBytes(source));
        verify(mapper).updateById(any(FileInfo.class));
        verify(events).publishEvent(any(KnowledgeChangedEvent.class));
    }

    @Test void anExplicitCodeRepairCanCorrectAnIndexedFormulaAtTheSameSourceLocation() throws Exception {
        var base = extraction("Synthetic indexed heading", STRUCTURED_PIPELINE_VERSION, null, true);
        var page = base.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        blocks.add(new Block("p1-prefix", "para", "<img", "<img", 1, new double[]{2, 81, 11, 101},
                120, 160, .94, "accepted", true, -1, -1));
        blocks.add(new Block("p1-suffix", "para", "synthetic.png\">", "synthetic.png\">", 1, new double[]{99, 79, 115, 102},
                120, 160, .94, "accepted", true, -1, -1));
        var original = DocumentMarkdownWriter.render(new Extraction("ok", base.text(), base.chars(), null, sourceRevision,
                base.pipelineVersion(), List.of(new Page(1, 120, 160, "pt", "ocr", blocks)),
                new QualityReport(1, 1, 1, 0, .94, List.of(), false, true)));
        publish(original);
        files.confirmStructuredFormula(93L, "p1-formula", sourceRevision, "x=8", "x=8");
        var indexed = store.read(93L, source, info.getTextContent()).orElseThrow();
        assertTrue(indexed.pages().getFirst().blocks().get(1).indexed());
        var correction = new FileStorageService.FormulaCodeCorrection(1, "p1-formula", "x=8",
                "<img src=\"synthetic.png\">", "html", List.of("p1-prefix", "p1-suffix"));
        var repaired = files.correctFormulaCode(93L, "published", sourceRevision, store.artifactRevision(indexed), List.of(correction));
        assertEquals(1, repaired.get("corrected"));
        var saved = store.read(93L, source, info.getTextContent()).orElseThrow();
        var repairedBlocks = saved.pages().getFirst().blocks();
        assertEquals("code", repairedBlocks.get(1).type());
        assertArrayEquals(new double[]{2, 79, 115, 102}, repairedBlocks.get(1).rect());
        assertFalse(repairedBlocks.get(2).indexed());
        assertEquals(-1, repairedBlocks.get(3).markdownStart());
        assertFalse(saved.text().contains("x=8"));
        assertTrue(saved.text().contains("<img src=\"synthetic.png\">"));
        assertEquals(1, saved.markdown().split("<img", -1).length - 1);
    }

    @Test void existingOriginalImageIsReadableWithoutReviewWhileUnresolvedContentStillCounts() throws Exception {
        var old = extraction("Cedar published", PIPELINE_VERSION, null, false);
        publish(old);
        String retained = image(Color.GREEN);
        String missing = "assets/" + "f".repeat(64) + ".png";
        String question = "What is the synthetic figure's value?";
        var fixture = extraction("Maple latest", STRUCTURED_PIPELINE_VERSION, null, true);
        var blocks = new ArrayList<>(fixture.pages().getFirst().blocks());
        double[] rect = {10, 105, 100, 145};
        blocks.add(new Block("p1-image", "figure", "", "", 1, rect, 120, 160, null,
                "failed", false, -1, -1, 0, retained, null, null, null));
        blocks.add(new Block("p1-missing", "image", "", "", 1, rect, 120, 160, null,
                "non_text", false, -1, -1, 0, missing, null, null, null));
        blocks.add(new Block("p1-question", "figure", question, question, 1, rect, 120, 160, .2,
                "vision_uncertain", false, -1, -1, 0, retained, null, null, null, null, -1, -1,
                new Presentation(null, "block", null, null, null, "page-image:p1-question", question)));
        blocks.add(new Block("p1-image-local-scan", "para", "", "", 1, rect, 120, 160, null,
                "local_scan_failed", false, -1, -1, 0, retained, null, null, "；结果：request_failed；尝试次数：1",
                null, -1, -1, new Presentation(null, "annotation", null, null, null,
                        "local-scan:" + DocumentStructureClient.PROFILE + ":" + retained)));
        blocks.add(new Block("p1-table", "table", "Synthetic cell", "Synthetic cell", 1, rect, 120, 160, .2,
                "low_confidence", false, -1, -1));
        var candidate = DocumentMarkdownWriter.render(new Extraction(fixture.status(), fixture.text(), fixture.chars(),
                fixture.error(), sourceRevision, fixture.pipelineVersion(),
                List.of(new Page(1, 120, 160, "pt", "ocr", blocks)), fixture.report()));
        store.savePendingScan(93L, source, candidate);

        var shown = files.markdownOf(93L);
        var review = (Map<?, ?>) shown.get("reviewSummary");
        assertEquals(1L, review.get("formulaCount"));
        assertEquals(4L, review.get("otherCount"));
        assertEquals(5L, review.get("total"));
        assertEquals(candidate.markdown(), shown.get("markdown"));
        assertTrue(candidate.markdown().contains(retained));
        assertFalse(candidate.markdown().contains("图片识别状态"));
        assertEquals(old.text(), shown.get("indexedMarkdown"));
        assertEquals(candidate.text(), shown.get("reviewMarkdown"));
        var reader = files.markdownOf(93L, "latest", sourceRevision, (String) shown.get("artifactRevision"), true);
        var projected = new LinkedHashMap<>(shown);
        projected.remove("reviewMarkdown");
        projected.remove("indexedMarkdown");
        projected.put("indexedMarkdownChars", old.text().length());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.valueToTree(projected), json.valueToTree(reader));
        for (var version : List.of("latest", "published")) {
            var retrieval = (Map<?, ?>) files.markdownOf(93L, version, null, null).get("retrievalReview");
            assertEquals(4L, retrieval.get("excludedOtherCount"));
            assertEquals(false, retrieval.get("canPublish"));
        }
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void removedCandidateReturnsConflictForReaderAndExportsWithoutServingPublishedContent() throws Exception {
        publish(extraction("Published heading", PIPELINE_VERSION, null, false));
        var candidate = extraction("Draft heading", STRUCTURED_PIPELINE_VERSION, null, false);
        store.savePendingScan(93L, source, candidate);
        var mvc = MockMvcBuilders.standaloneSetup(new DocumentExtractionController(files, null, null, null, null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String path = "/api/files/93/markdown";
        mvc.perform(get(path).param("version", "candidate").param("reader", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.selectedVersion").value("candidate"));
        store.clearPendingScan(93L, source);
        for (String endpoint : List.of(path, path + "/download", path + "/bundle")) {
            mvc.perform(get(endpoint).param("version", "candidate").param("reader", "true"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(409))
                    .andExpect(jsonPath("$.msg").value("新扫描版本已变化或已入库，请重新加载 Markdown"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
        mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.selectedVersion").value("published"));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void onlyLatestFallsBackAndStaleSourceOrArtifactIsRejected() throws Exception {
        var old=extraction("Cedar old",PIPELINE_VERSION,null,false); publish(old);
        assertEquals("published",files.markdownOf(93L).get("selectedVersion"));
        assertThrows(IllegalStateException.class,() -> files.markdownOf(93L,"candidate",null,null));
        assertThrows(IllegalArgumentException.class,() -> files.markdownOf(93L,"unknown",null,null));
        var candidate=extraction("Maple latest",STRUCTURED_PIPELINE_VERSION,null,false);
        store.savePendingScan(93L,source,candidate);
        var shown=files.markdownOf(93L); String artifact=(String)shown.get("artifactRevision");
        assertThrows(IllegalStateException.class,() -> files.markdownBytes(93L,"latest","f".repeat(64),artifact));
        store.savePendingScan(93L,source,extraction("Birch changed scan",STRUCTURED_PIPELINE_VERSION,null,false));
        assertThrows(IllegalStateException.class,() -> files.markdownBundle(93L,"candidate",sourceRevision,artifact));
        assertThrows(IllegalStateException.class,() -> files.publishScan(93L,sourceRevision,artifact));
        Files.writeString(source,"A different synthetic source");
        assertThrows(IllegalStateException.class,() -> files.markdownOf(93L,"candidate",null,null));
        assertEquals("not_processed",files.markdownOf(93L).get("status"));
        assertEquals(old.text(),info.getTextContent()); verifyNoInteractions(events);
    }

    @Test void lastFormulaConfirmationStaysStagedAndSeparatePublicationRequiresItsExactReviewedRevision() throws Exception {
        var old=extraction("Cedar old",PIPELINE_VERSION,null,false); publish(old);
        store.savePendingScan(93L,source,extraction("Maple latest",STRUCTURED_PIPELINE_VERSION,null,true));
        String before=(String)files.markdownOf(93L).get("artifactRevision");
        assertThrows(IllegalStateException.class,() -> files.publishScan(93L,sourceRevision,before));
        assertThrows(IllegalStateException.class,() -> files.confirmStructuredFormula(93L,"p1-formula",sourceRevision,"x=8","x=3",true,"f".repeat(64)));
        files.confirmStructuredFormula(93L,"p1-formula",sourceRevision,"x=8","x=3",true,before);
        assertEquals(old.text(),info.getTextContent()); verifyNoInteractions(events);
        var after=files.markdownOf(93L);
        assertNotEquals(before,after.get("artifactRevision"));
        assertEquals(true,((Map<?,?>)after.get("retrievalReview")).get("canPublish"));
        assertThrows(IllegalStateException.class,() -> files.publishScan(93L,sourceRevision,before));
        files.publishScan(93L,sourceRevision,(String)after.get("artifactRevision"));
        assertTrue(info.getTextContent().contains("Maple latest")); assertTrue(info.getTextContent().contains("x=3"));
        assertEquals("published",files.markdownOf(93L).get("selectedVersion"));
        assertTrue(store.readPendingScan(93L,source).isEmpty());
        verify(events).publishEvent(any(org.dyh.learnhub.common.KnowledgeChangedEvent.class));
        assertThrows(IllegalStateException.class,() -> files.publishScan(93L,sourceRevision,(String)after.get("artifactRevision")));
    }

    @Test void candidateFromAnOldScanProfileNeverOverridesPublishedMarkdown() throws Exception {
        var old=extraction("Cedar published",PIPELINE_VERSION,null,false); publish(old);
        var current=extraction("Maple scan",STRUCTURED_PIPELINE_VERSION,null,false);
        store.savePendingScan(93L,source,current);
        var incompatible=extraction("Birch obsolete profile",LEGACY_STRUCTURED_PIPELINE_VERSION,null,false);
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(
                work.resolve("uploads/.derived/93/pending-scan.json").toFile(),incompatible);
        assertEquals("published",files.markdownOf(93L).get("selectedVersion"));
        assertEquals(old.markdown(),files.markdownOf(93L).get("markdown"));
        assertEquals(false,files.markdownOf(93L).get("candidateAvailable"));
        assertThrows(IllegalStateException.class,() -> files.markdownBytes(93L,"candidate",null,null));
        verifyNoInteractions(events);
    }

    private Extraction withIndexedFormula(Extraction base, String id, String latex, double[] rect) {
        var page = base.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        blocks.add(new Block(id, "formula", latex, latex, 1, rect, page.width(), page.height(), .99,
                "accepted", true, -1, -1, 0, null, latex, "recognized", null));
        return DocumentMarkdownWriter.render(new Extraction(base.status(), base.text(), base.chars(), base.error(), sourceRevision,
                base.pipelineVersion(), List.of(new Page(1, page.width(), page.height(), page.coordinateUnit(), page.method(), blocks)),
                base.report()));
    }

    @Test void publicationBlockersExposeMissingFormulasAndBulkRetainsWithOriginalIndexAndLocation() throws Exception {
        double[] rect = {10, 80, 100, 100};
        String latex = "x=5\\tag{3-1}";
        var old = withIndexedFormula(extraction("Synthetic published heading", PIPELINE_VERSION, null, false), "old-formula", latex, rect);
        var candidate = extraction("Synthetic candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(old);
        store.savePendingScan(93L, source, candidate);
        var shown = files.markdownOf(93L);
        var review = (Map<?, ?>) shown.get("reviewSummary");
        var retrieval = (Map<?, ?>) shown.get("retrievalReview");
        assertEquals(0L, review.get("total"));
        assertEquals(false, retrieval.get("canPublish"));
        var missing = (List<?>) retrieval.get("unpreservedFormulas");
        assertEquals(1, missing.size());
        var item = (Map<?, ?>) missing.getFirst();
        assertEquals("old-formula", item.get("blockId"));
        assertEquals(1, item.get("page"));
        assertEquals(latex, item.get("latex"));
        assertEquals(true, item.get("canBulkRetain"));
        assertArrayEquals(rect, (double[]) item.get("rect"));

        String revision = (String) shown.get("artifactRevision");
        String publishedRevision = (String) retrieval.get("publishedArtifactRevision");
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,
                () -> files.retainPublishedFormulas(93L, sourceRevision, revision, "f".repeat(64)));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,
                () -> files.retainPublishedFormula(93L, sourceRevision, "f".repeat(64), publishedRevision, 1, "old-formula"));

        var response = files.retainPublishedFormulas(93L, sourceRevision, revision, publishedRevision);
        assertEquals(1, response.get("retained"));
        assertEquals(0, response.get("remaining"));
        assertNotEquals(revision, response.get("artifactRevision"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var retained = saved.pages().getFirst().blocks().getLast();
        assertEquals(latex, retained.latex());
        assertArrayEquals(rect, retained.rect());
        assertTrue(retained.indexed());
        assertEquals(retained.markdown(), saved.markdown().substring(retained.markdownStart(), retained.markdownEnd()));
        assertTrue(saved.text().substring(retained.start(), retained.end()).contains(latex));
        assertTrue(saved.text().contains("Synthetic candidate heading"));
        assertEquals(old.text(), info.getTextContent());
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void indexedCandidateFormulaRequiresIndividualSelectionAndPartialOverlapCannotReplaceIt() throws Exception {
        var rect = new double[]{10, 80, 100, 100};
        var old = withIndexedFormula(extraction("Synthetic published heading", PIPELINE_VERSION, null, false), "old-formula", "x=5", rect);
        var base = extraction("Synthetic candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(old);
        var partial = withIndexedFormula(base, "new-formula", "x=3", new double[]{50, 80, 120, 100});
        store.savePendingScan(93L, source, partial);
        var retrieval = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        String publishedRevision = (String) retrieval.get("publishedArtifactRevision");
        var blocked = (Map<?, ?>) ((List<?>) retrieval.get("unpreservedFormulas")).getFirst();
        assertEquals(false, blocked.get("canRetain"));
        assertEquals("new-formula", blocked.get("candidateBlockId"));
        assertThrows(IllegalArgumentException.class, () -> files.retainPublishedFormula(93L, sourceRevision,
                store.artifactRevision(partial), publishedRevision, 1, "old-formula"));

        var aligned = withIndexedFormula(base, "new-formula", "x=3", rect);
        store.savePendingScan(93L, source, aligned);
        String revision = store.artifactRevision(aligned);
        assertThrows(IllegalArgumentException.class, () -> files.retainPublishedFormula(93L, sourceRevision,
                revision, publishedRevision, 1, "old-formula", true));
        assertEquals(0, files.retainPublishedFormulas(93L, sourceRevision, revision, publishedRevision).get("retained"));
        assertEquals(1, files.retainPublishedFormula(93L, sourceRevision, revision, publishedRevision, 1, "old-formula").get("retained"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        assertEquals(2, saved.pages().getFirst().blocks().size());
        var retained = saved.pages().getFirst().blocks().getLast();
        assertEquals("new-formula", retained.id());
        assertEquals("x=5", retained.latex());
        assertTrue(saved.text().contains("Synthetic candidate heading"));
        assertFalse(saved.text().contains("x=3"));
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void explicitAlongsideActionRestoresOneOverlappingPublishedFormulaAndKeepsBothCandidateFormulas() throws Exception {
        var rect = new double[]{10, 80, 100, 100};
        String latex = "x=5\\tag{3-1}";
        var publishedBase = extraction("Synthetic published heading", PIPELINE_VERSION, null, false);
        var old = withIndexedFormula(publishedBase, "old-formula", latex, rect);
        old = withIndexedFormula(old, "other-old-formula", "x=6", new double[]{20, 130, 100, 145});
        var candidateBase = extraction("Synthetic candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        var candidate = withIndexedFormula(candidateBase, "new-first", "x=3", new double[]{0, 78, 60, 90});
        candidate = withIndexedFormula(candidate, "new-second", "x=4", new double[]{50, 90, 120, 106});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        var retrieval = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        var blocked = (Map<?, ?>) ((List<?>) retrieval.get("unpreservedFormulas")).getFirst();
        assertEquals(false, blocked.get("canRetain"));
        assertEquals(false, blocked.get("canBulkRetain"));
        assertEquals(true, blocked.get("canRetainAlongside"));
        assertEquals(2, blocked.get("overlappingFormulaCount"));

        String revision = store.artifactRevision(candidate);
        String oldRevision = store.artifactRevision(old);
        var result = files.retainPublishedFormula(93L, sourceRevision, revision, oldRevision, 1, "old-formula", true);
        assertEquals(1, result.get("retained"));
        assertEquals(1, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        assertTrue(blocks.stream().anyMatch(block -> "new-first".equals(block.id()) && "x=3".equals(block.latex())));
        assertTrue(blocks.stream().anyMatch(block -> "new-second".equals(block.id()) && "x=4".equals(block.latex())));
        var restored = blocks.stream().filter(block -> latex.equals(block.latex())).findFirst().orElseThrow();
        assertNotEquals("old-formula", restored.id());
        assertTrue(restored.indexed());
        assertArrayEquals(rect, restored.rect());
        assertTrue(saved.text().contains("Synthetic candidate heading"));
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void choosingTheUniqueCandidateKeepsThePrintedNumberAndOnlyResolvesTheSelectedPublishedFormula() throws Exception {
        double[] rect = {10, 78, 109, 99};
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false), "old-formula", "x=5\\tag{3-1}", rect);
        old = withIndexedFormula(old, "unrelated-old", "z=9", new double[]{15, 125, 99, 145});
        var candidate = withIndexedFormula(extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "candidate-formula", "x=3", new double[]{13, 80, 64, 98});
        candidate = withIndexedFormula(candidate, "unrelated-candidate", "y=2", new double[]{15, 103, 76, 118});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        var report = (FileStorageService.ReviewExtractionReport) files.extractionForReview(93L);
        var retrieval = report.scanCandidate().retrievalReview();
        String publishedRevision = (String) retrieval.get("publishedArtifactRevision");
        String revision = (String) retrieval.get("candidateArtifactRevision");
        assertEquals(sourceRevision, retrieval.get("candidateSourceRevision"));
        var first = (Map<?, ?>) ((List<?>) retrieval.get("unpreservedFormulas")).getFirst();
        assertEquals(false, first.get("canRetain"));
        assertEquals(true, first.get("canUsePublished"));
        assertEquals(true, first.get("canUseCandidate"));
        assertEquals(.99, first.get("confidence"));
        assertEquals("candidate", first.get("confidenceSource"));
        var other = (Map<?, ?>) ((List<?>) retrieval.get("unpreservedFormulas")).getLast();
        assertEquals(.99, other.get("confidence"));
        assertEquals("published", other.get("confidenceSource"));
        assertEquals("x=3", first.get("candidateLatex"));
        assertEquals("x=3\n\\tag{3-1}", first.get("candidateResolutionLatex"));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-formula", "candidate", null);
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(1, result.get("remaining"));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        var chosen = blocks.stream().filter(block -> "candidate-formula".equals(block.id())).findFirst().orElseThrow();
        assertEquals("x=3\n\\tag{3-1}", chosen.latex());
        assertArrayEquals(rect, chosen.rect());
        assertTrue(chosen.indexed());
        assertEquals("y=2", blocks.stream().filter(block -> "unrelated-candidate".equals(block.id())).findFirst().orElseThrow().latex());
        var remaining = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, remaining.get("canPublish"));
        assertEquals(List.of("unrelated-old"), ((List<?>) remaining.get("unpreservedFormulas")).stream()
                .map(item -> ((Map<?, ?>) item).get("blockId")).toList());
        files.resolvePublishedFormula(93L, new FileStorageService.PublishedFormulaResolution(sourceRevision,
                (String) result.get("artifactRevision"), publishedRevision, 1, "unrelated-old", "published", null));
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void selectedVersionsAcrossPagesChangeOnlyTheRequestedFormulasInTheDraft() throws Exception {
        writeFormulaCropPdf(3);
        var old = formulaPages(PIPELINE_VERSION, List.of("x=1", "y=2", "z=3"));
        var candidate = formulaPages(STRUCTURED_PIPELINE_VERSION, List.of("x=10", "y=20", "z=30"));
        publish(old);
        var publishedPin = store.artifactRevision(old);
        var candidatePin = store.artifactRevision(candidate);
        var selected = List.of(new FileStorageService.BlockRecognitionRef(1, "eq"),
                new FileStorageService.BlockRecognitionRef(3, "eq"));
        double[] selectedRect = {10, 80, 50, 102};
        files.saveFormulaCropRegion(93L, new FileStorageService.FormulaCropRequest("published", sourceRevision,
                publishedPin, 1, "eq", selectedRect));
        for (String choice : List.of("published", "candidate")) {
            store.savePendingScan(93L, source, candidate);
            var request = new FileStorageService.SelectedFormulaDecision(sourceRevision, candidatePin, publishedPin, choice, selected);
            var result = files.resolveSelectedFormulas(93L, request);
            assertEquals(2, result.get("resolved"));
            assertEquals(1, result.get("remaining"));
            var saved = store.readPendingScan(93L, source).orElseThrow();
            assertEquals(store.artifactRevision(saved), result.get("artifactRevision"));
            for (int i : List.of(0, 2)) {
                var block = saved.pages().get(i).blocks().getFirst();
                assertEquals(("published".equals(choice) ? old : candidate).pages().get(i).blocks().getFirst().latex(), block.latex());
                assertArrayEquals(i == 0 ? selectedRect : old.pages().get(i).blocks().getFirst().rect(), block.rect());
                assertTrue(block.indexed());
                assertNotNull(block.latexMessage());
            }
            var untouched = saved.pages().get(1).blocks().getFirst();
            assertEquals("y=20", untouched.latex());
            assertEquals(candidate.pages().get(1).blocks().getFirst().latexMessage(), untouched.latexMessage());
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolveSelectedFormulas(93L, request));
            assertEquals(publishedPin, store.artifactRevision(store.read(93L, source, info.getTextContent()).orElseThrow()));
        }
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    private Extraction formulaPages(String pipeline, List<String> latex) {
        var pages = new ArrayList<Page>();
        for (int i = 0; i < latex.size(); i++) {
            int page = i + 1;
            String content = latex.get(i);
            var formula = new Block("eq", "formula", content, content, page, new double[]{10, 80, 100, 100}, 120, 160,
                    .93, "accepted", true, -1, -1, 0, null, content, "recognized", null);
            pages.add(new Page(page, 120, 160, "pt", "ocr", List.of(formula)));
        }
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, pipeline, pages,
                new QualityReport(pages.size(), pages.size(), 0, 0, .93, List.of(), false, false)));
    }

    @Test void selectedFormulaVersionsNeverFallBackToTheEntireReportOrSettleAnUnselectedDuplicate() throws Exception {
        var old = withIndexedFormula(extraction("Old heading", PIPELINE_VERSION, null, false), "selected", "a=5", new double[]{5, 65, 50, 75});
        old = withIndexedFormula(old, "unselected", "a=5", new double[]{15, 120, 90, 140});
        var candidate = extraction("Draft heading", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String draftPin = store.artifactRevision(candidate), publishedPin = store.artifactRevision(old);
        var selected = new FileStorageService.BlockRecognitionRef(1, "selected");
        var unknown = new FileStorageService.BlockRecognitionRef(1, "outdated");
        for (var refs : List.of(List.<FileStorageService.BlockRecognitionRef>of(), List.of(selected, selected), List.of(selected))) {
            var request = new FileStorageService.SelectedFormulaDecision(sourceRevision, draftPin, publishedPin, "published", refs);
            assertThrows(IllegalArgumentException.class, () -> files.resolveSelectedFormulas(93L, request));
        }
        var absent = new FileStorageService.SelectedFormulaDecision(sourceRevision, draftPin, publishedPin, "published", List.of(selected, unknown));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolveSelectedFormulas(93L, absent));
        var badChoice = new FileStorageService.SelectedFormulaDecision(sourceRevision, draftPin, publishedPin, "candidate", List.of(selected));
        assertThrows(IllegalArgumentException.class, () -> files.resolveSelectedFormulas(93L, badChoice));
        var stale = new FileStorageService.SelectedFormulaDecision(sourceRevision, draftPin, "a".repeat(64), "published", List.of(selected));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolveSelectedFormulas(93L, stale));
        assertEquals(draftPin, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));
        var both = new FileStorageService.SelectedFormulaDecision(sourceRevision, draftPin, publishedPin, "published",
                List.of(selected, new FileStorageService.BlockRecognitionRef(1, "unselected")));
        assertEquals(2, files.resolveSelectedFormulas(93L, both).get("resolved"));
        assertEquals(2, store.readPendingScan(93L, source).orElseThrow().pages().getFirst().blocks().stream()
                .filter(block -> "formula".equals(block.type()) && "a=5".equals(block.latex())).count());
        verifyNoInteractions(events);
    }

    @Test void excludingAnOldFormulaChangesOnlyThePinnedDraftDecision() throws Exception {
        var rect = new double[]{20, 80, 100, 100};
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false), "old-noise", "x=5", rect);
        var candidate = codeCandidate("begin\n  输出 y=7\nend", new double[]{15, 70, 108, 110}, null);
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate), publishedRevision = store.artifactRevision(old);
        var initialReview = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, initialReview.get("canPublish"));
        var pending = (Map<?, ?>) ((List<?>) initialReview.get("unpreservedFormulas")).getFirst();
        assertEquals(true, pending.get("canExclude"));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L,
                new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, "f".repeat(64),
                        1, "old-noise", "exclude", null)));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-noise", "exclude", null);
        var response = files.resolvePublishedFormula(93L, decision);
        assertEquals(1, response.get("resolved"));
        assertEquals(0, response.get("remaining"));
        assertNotEquals(revision, response.get("artifactRevision"));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var marker = saved.pages().getFirst().blocks().getLast();
        assertTrue(DocumentBlockReview.isPublishedFormulaExclusion(marker));
        assertFalse(marker.indexed());
        assertEquals(-1, marker.start());
        assertEquals(-1, marker.markdownStart());
        assertThrows(IllegalArgumentException.class, () -> DocumentBlockReview.requireContentBlock(marker));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.valueToTree(candidate.pages().getFirst().blocks()), json.valueToTree(saved.pages().getFirst().blocks().stream()
                .filter(block -> !DocumentBlockReview.isPublishedFormulaExclusion(block)).toList()));
        assertEquals(candidate.text(), saved.text());
        assertEquals(candidate.markdown(), saved.markdown());
        assertEquals(candidate.report(), saved.report());
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        assertEquals(old.text(), info.getTextContent());

        var picture = new Block("picture", "figure", "", "", 1, rect, 120, 160, null, "non_text", false,
                -1, -1, 0, image(Color.BLUE), null, null, null);
        assertTrue(isCompletedPage(new Page(1, 120, 160, "pt", "vision", List.of(picture, marker))));
        assertFalse(isCompletedPage(new Page(1, 120, 160, "pt", "ocr", List.of(marker))));

        // A separately published correction at the same coordinates supersedes the old decision's fingerprint.
        var changedOld = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false), "old-noise", "x=8", rect);
        publish(changedOld);
        var changedReview = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, changedReview.get("canPublish"));
        assertEquals(1, ((List<?>) changedReview.get("unpreservedFormulas")).size());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void retainingCodeConfirmsDuplicateFigureAnnotationsWithoutChangingContentOrOffsets() throws Exception {
        String figureSource = image(Color.BLUE);
        var sourceRect = new double[]{10, 42, 110, 118};
        var figure = new Block("old-pseudocode", "figure", "算法示意", "算法示意", 1, sourceRect, 120, 160, .99,
                "accepted", true, -1, -1, 0, figureSource, null, null, null, null, -1, -1,
                new Presentation(null, "block", null, null, null, "original-pseudocode"));
        String latex = "S(j+2)";
        var annotations = List.of("annotation-a", "annotation-b").stream().map(id -> new Block(id, "formula", "", latex,
                1, sourceRect, 120, 160, .99, "accepted", true, -1, -1, 0, figureSource, latex, "recognized", null,
                null, -1, -1, new Presentation(null, "annotation", null, null, null, "original-pseudocode"))).toList();
        var old = appendReviewBlocks(extraction("旧版算法", PIPELINE_VERSION, null, false), figure, annotations.get(0), annotations.get(1));
        String goodCode = "begin\n  输出S(j + 2)作为结果\nend";
        var candidate = codeCandidate(goodCode, new double[]{9.6, 44, 59, 115}, null);
        publish(old);
        store.savePendingScan(93L, source, candidate);

        var review = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, review.get("canPublish"));
        var pending = (List<?>) review.get("unpreservedFormulas");
        assertEquals(2, pending.size());
        var first = (Map<?, ?>) pending.getFirst();
        var second = (Map<?, ?>) pending.getLast();
        var covering = (Map<?, ?>) first.get("coveringContent");
        assertEquals(covering, second.get("coveringContent"));
        assertEquals("new-pseudocode", covering.get("blockId"));
        assertEquals("code", covering.get("type"));
        assertEquals(goodCode, covering.get("text"));
        assertEquals(2L, covering.get("count"));
        for (String action : List.of("canRetain", "canBulkRetain", "canRecognize", "canUsePublished", "canUseCandidate"))
            assertEquals(false, first.get(action));
        String revision = store.artifactRevision(candidate), publishedRevision = store.artifactRevision(old);
        assertEquals(0, files.retainPublishedFormulas(93L, sourceRevision, revision, publishedRevision).get("retained"));
        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "annotation-a", "content", null);
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(0, result.get("remaining"));
        assertEquals(2, result.get("resolved"));
        assertNotEquals(revision, result.get("artifactRevision"));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        assertEquals(candidate.text(), saved.text());
        assertEquals(candidate.markdown(), saved.markdown());
        assertEquals(candidate.pages().getFirst().blocks().size(), saved.pages().getFirst().blocks().size());
        var before = candidate.pages().getFirst().blocks().getLast();
        var after = saved.pages().getFirst().blocks().getLast();
        assertEquals(before.type(), after.type());
        assertArrayEquals(before.rect(), after.rect());
        assertEquals(before.start(), after.start());
        assertEquals(before.end(), after.end());
        assertEquals(before.markdownStart(), after.markdownStart());
        assertEquals(before.markdownEnd(), after.markdownEnd());
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));

        store.savePendingScan(93L, source, candidate);
        var exclusion = files.resolvePublishedFormula(93L, new FileStorageService.PublishedFormulaResolution(sourceRevision,
                revision, publishedRevision, 1, "annotation-b", "exclude", null));
        assertEquals(2, exclusion.get("resolved"));
        assertEquals(0, exclusion.get("remaining"));
        var excluded = store.readPendingScan(93L, source).orElseThrow();
        assertEquals(candidate.text(), excluded.text());
        assertEquals(candidate.markdown(), excluded.markdown());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.valueToTree(candidate.pages().getFirst().blocks()), json.valueToTree(excluded.pages().getFirst().blocks().stream()
                .filter(block -> !DocumentBlockReview.isPublishedFormulaExclusion(block)).toList()));
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));

        // The exact same token in changed code needs a fresh confirmation, and identifier suffixes are not matches.
        store.savePendingScan(93L, source, codeCandidate(goodCode + "\n停止", before.rect(), after.latexMessage()));
        assertEquals(false, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        var otherIdentifier = codeCandidate("begin\n  输出XS(j+2)作为结果\nend", before.rect(), after.latexMessage());
        store.savePendingScan(93L, source, otherIdentifier);
        var otherReview = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, otherReview.get("canPublish"));
        assertNull(((Map<?, ?>) ((List<?>) otherReview.get("unpreservedFormulas")).getFirst()).get("coveringContent"));
        assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L,
                new FileStorageService.PublishedFormulaResolution(sourceRevision, store.artifactRevision(otherIdentifier),
                        publishedRevision, 1, "annotation-a", "content", null)));

        store.savePendingScan(93L, source, codeCandidate(goodCode, new double[]{20, 124, 80, 141}, after.latexMessage()));
        var movedReview = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(false, movedReview.get("canPublish"));
        assertNull(((Map<?, ?>) ((List<?>) movedReview.get("unpreservedFormulas")).getFirst()).get("coveringContent"));
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    private Extraction codeCandidate(String code, double[] rect, String message) {
        var block = new Block("new-pseudocode", "code", code, code, 1, rect, 120, 160, .99, "accepted", true,
                -1, -1, 0, null, null, null, message);
        return appendReviewBlocks(extraction("新版算法", STRUCTURED_PIPELINE_VERSION, null, false), block);
    }

    private Extraction appendReviewBlocks(Extraction base, Block... added) {
        var page = base.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        blocks.addAll(List.of(added));
        return DocumentMarkdownWriter.render(new Extraction(base.status(), base.text(), base.chars(), base.error(), sourceRevision,
                base.pipelineVersion(), List.of(new Page(1, page.width(), page.height(), page.coordinateUnit(), page.method(), blocks)),
                base.report()));
    }

    private void writeFormulaCropPdf(int pageCount) throws Exception {
        try (var pdf = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 160));
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.setNonStrokingColor(Color.RED);
                content.addRect(21, 66, 12, 6);
                content.fill();
                content.setNonStrokingColor(Color.BLUE);
                content.addRect(98, 66, 12, 6);
                content.fill();
            }
            for (int number = 2; number <= pageCount; number++) pdf.addPage(new PDPage(new PDRectangle(120, 160)));
            pdf.save(source.toFile());
        }
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info.setSize(Files.size(source));
    }

    @Test void confirmedRasterFormulaKeepsTheSelectedPixelsAndCanBeRedrawnAgain() throws Exception {
        source = source.resolveSibling("synthetic.png");
        var bitmap = new BufferedImage(120, 160, BufferedImage.TYPE_INT_RGB);
        var graphics = bitmap.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, 120, 160);
        graphics.setColor(Color.RED);
        graphics.fillRect(25, 90, 8, 5);
        graphics.dispose();
        ImageIO.write(bitmap, "png", source.toFile());
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info.setExt("png");
        info.setStoreName("synthetic.png");
        info.setSize(Files.size(source));
        var input = extraction("Raster heading", STRUCTURED_PIPELINE_VERSION, null, true);
        var page = input.pages().getFirst();
        input = DocumentMarkdownWriter.render(new Extraction(input.status(), input.text(), input.chars(), null,
                sourceRevision, input.pipelineVersion(), List.of(new Page(1, 120, 160, "px", page.method(),
                page.blocks())), input.report()));
        store.savePendingScan(93L, source, input);
        String revision = store.artifactRevision(input);
        var selected = new double[]{18, 84, 42, 102};
        files.saveFormulaCropRegion(93L, new FileStorageService.FormulaCropRequest("candidate", sourceRevision, revision,
                1, "p1-formula", selected));
        var confirmed = files.reviewExtractionBlock(93L, new FileStorageService.BlockReview("candidate", sourceRevision,
                revision, 1, "p1-formula", "confirm", "x=9", "formula", null));
        assertArrayEquals(selected, ((Block) confirmed.get("block")).rect());
        String approvedRevision = (String) confirmed.get("artifactRevision");
        var area = files.formulaCropRegion(93L, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                approvedRevision, 1, "p1-formula", null));
        assertTrue(area.manual());
        var redrawn = new double[]{14, 80, 50, 110};
        files.saveFormulaCropRegion(93L, new FileStorageService.FormulaCropRequest("candidate", sourceRevision,
                approvedRevision, 1, "p1-formula", redrawn, area.cropRevision()));
        var crop = files.extractionBlockCrop(93L, 1, "p1-formula", sourceRevision, "candidate", approvedRevision);
        assertArrayEquals(redrawn, crop.rect());
        assertTrue(hasColor(ImageIO.read(new ByteArrayInputStream(crop.png())), Color.RED));
    }

    @Test void publishedFormulaWithoutCoordinatesCanBeRedrawnRecognizedAndConfirmed() throws Exception {
        writeFormulaCropPdf(1);
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "missing", "x=6", null);
        var candidate = extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String publishedRevision = store.artifactRevision(old);
        String revision = store.artifactRevision(candidate);
        var before = files.formulaCropRegion(93L, new FileStorageService.FormulaCropRequest("published",
                sourceRevision, publishedRevision, 1, "missing", null));
        assertNull(before.rect());
        assertEquals(120, before.width());
        assertEquals(160, before.height());
        double[] drawn = {10, 80, 60, 102};
        files.saveFormulaCropRegion(93L, new FileStorageService.FormulaCropRequest("published", sourceRevision,
                publishedRevision, 1, "missing", drawn, ""));
        var recognizer = mock(DocumentBlockRecognition.class);
        files.setBlockRecognition(recognizer);
        when(recognizer.recognizeSingleCrop(any(byte[].class), any(Block.class), eq("vision")))
                .thenReturn(new DocumentBlockRecognition.Preview("x=9", "formula", "vision"));
        var preview = files.recognizePublishedFormula(93L, new FileStorageService.PublishedFormulaRecognition(
                sourceRevision, revision, publishedRevision, 1, "missing", "vision"));
        var confirmed = files.resolvePublishedFormula(93L, new FileStorageService.PublishedFormulaResolution(
                sourceRevision, revision, publishedRevision, 1, "missing", "recognized", preview.content()));
        assertEquals(0, confirmed.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow().pages().getFirst().blocks().stream()
                .filter(block -> "x=9".equals(block.latex())).findFirst().orElseThrow();
        assertArrayEquals(drawn, saved.rect());
    }

    @Test void rerecognizingASharedAreaPreviewsOnePublishedCropAndStoresOnlyTheConfirmedFormula() throws Exception {
        writeFormulaCropPdf(1);
        double[] firstRect = {10, 80, 65, 100};
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "old-first", "x=5\\tag{2}", firstRect);
        old = withIndexedFormula(old, "old-second", "y=3", new double[]{60, 85, 115, 108});
        var candidate = withIndexedFormula(extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "shared-candidate", "x+y=9", new double[]{55, 82, 80, 106});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        var retrieval = ((FileStorageService.ReviewExtractionReport) files.extractionForReview(93L)).scanCandidate().retrievalReview();
        var rows = (List<?>) retrieval.get("unpreservedFormulas");
        assertEquals(2, rows.size());
        var first = (Map<?, ?>) rows.getFirst();
        assertEquals(false, first.get("canUseCandidate"));
        assertEquals(true, first.get("canRecognize"));
        assertEquals("shared-candidate", first.get("candidateBlockId"));
        assertTrue(first.get("reason").toString().contains("另一条已发布公式"));

        String publishedRevision = store.artifactRevision(old);
        String revision = store.artifactRevision(candidate);
        var recognizer = mock(DocumentBlockRecognition.class);
        files.setBlockRecognition(recognizer);
        when(recognizer.recognizeSingleCrop(any(byte[].class), any(Block.class), eq("vision")))
                .thenReturn(new DocumentBlockRecognition.Preview("x=7", "formula", "vision"));
        var stale = new FileStorageService.PublishedFormulaRecognition(sourceRevision, "f".repeat(64), publishedRevision,
                1, "old-first", "vision");
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.recognizePublishedFormula(93L, stale));
        verifyNoInteractions(recognizer);
        var request = new FileStorageService.PublishedFormulaRecognition(sourceRevision, revision, publishedRevision,
                1, "old-first", "vision");
        var preview = files.recognizePublishedFormula(93L, request);
        assertEquals(new DocumentBlockRecognition.Preview("x=7\n\\tag{2}", "formula", "vision"), preview);
        var crop = ArgumentCaptor.forClass(byte[].class);
        verify(recognizer).recognizeSingleCrop(crop.capture(), argThat(block -> "old-first".equals(block.id())), eq("vision"));
        var image = ImageIO.read(new ByteArrayInputStream(crop.getValue()));
        assertTrue(hasColor(image, Color.RED));
        assertFalse(hasColor(image, Color.BLUE));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var publishedArea = files.formulaCropRegion(93L, new FileStorageService.FormulaCropRequest("published",
                sourceRevision, publishedRevision, 1, "old-first", null));
        assertArrayEquals(firstRect, publishedArea.rect());
        double[] correctedRect = {86, 80, 115, 102};
        files.saveFormulaCropRegion(93L, new FileStorageService.FormulaCropRequest("published", sourceRevision,
                publishedRevision, 1, "old-first", correctedRect, publishedArea.cropRevision()));
        assertEquals(preview, files.recognizePublishedFormula(93L, request));
        verify(recognizer, times(2)).recognizeSingleCrop(crop.capture(), argThat(block -> "old-first".equals(block.id())), eq("vision"));
        var corrected = ImageIO.read(new ByteArrayInputStream(crop.getValue()));
        assertTrue(hasColor(corrected, Color.BLUE));
        assertFalse(hasColor(corrected, Color.RED));

        var result = files.resolvePublishedFormula(93L, new FileStorageService.PublishedFormulaResolution(sourceRevision,
                revision, publishedRevision, 1, "old-first", "recognized", preview.content()));
        assertEquals(1, result.get("remaining"));
        var savedBlocks = store.readPendingScan(93L, source).orElseThrow().pages().getFirst().blocks();
        assertTrue(savedBlocks.stream().anyMatch(block -> "shared-candidate".equals(block.id()) && "x+y=9".equals(block.latex())));
        var resolved = savedBlocks.stream().filter(block -> preview.content().equals(block.latex())).findFirst().orElseThrow();
        assertArrayEquals(correctedRect, resolved.rect());
        assertTrue(resolved.indexed());
        var approvedArea = files.formulaCropRegion(93L, new FileStorageService.FormulaCropRequest("candidate",
                sourceRevision, (String) result.get("artifactRevision"), 1, resolved.id(), null));
        assertArrayEquals(correctedRect, approvedArea.rect());
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void confirmingSeveralEquationsInOneCropResolvesOnlyTheSelectedPublishedFormula() throws Exception {
        double[] firstRect = {10, 80, 65, 100};
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "old-first", "x=5\\tag{2}", firstRect);
        old = withIndexedFormula(old, "old-second", "y=3", new double[]{60, 85, 115, 108});
        var candidate = withIndexedFormula(extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "shared-candidate", "x+y=9", new double[]{55, 82, 80, 106});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String publishedRevision = store.artifactRevision(old);
        String revision = store.artifactRevision(candidate);
        String markdown = """
                Total profit

                $$
                x=7
                $$

                Total weight

                $$
                y=8
                $$
                """.strip();
        var invalid = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-first", "recognized", null, "markdown", "<script>unsafe</script>\n\n" + markdown);
        assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L, invalid));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-first", "recognized", null, "markdown", markdown);
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(1, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var savedBlocks = saved.pages().getFirst().blocks();
        assertTrue(savedBlocks.stream().anyMatch(block -> "shared-candidate".equals(block.id()) && "x+y=9".equals(block.latex())));
        var resolved = savedBlocks.stream().filter(block -> "markdown".equals(block.type())).findFirst().orElseThrow();
        assertArrayEquals(firstRect, resolved.rect());
        assertTrue(resolved.indexed());
        assertEquals(markdown, resolved.markdown());
        assertTrue(saved.markdown().contains(markdown));
        assertFalse(resolved.markdown().contains("\\tag"));
        var report = (FileStorageService.ReviewExtractionReport) files.extractionForReview(93L);
        var remaining = (List<?>) report.scanCandidate().retrievalReview().get("unpreservedFormulas");
        assertEquals("old-second", ((Map<?, ?>) remaining.getFirst()).get("blockId"));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void manuallyCorrectingAPublishedFormulaAsCodeUpdatesOnlyThePendingScan() throws Exception {
        double[] rect = {10, 80, 100, 100};
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "old-formula", "s=f(s)\\tag{1}", rect);
        var candidate = withIndexedFormula(extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "nearby-formula", "y=2", new double[]{10, 85, 100, 106});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String publishedRevision = store.artifactRevision(old);
        String revision = store.artifactRevision(candidate);
        String code = "line = re.sub(r\"\\s+\", \" \", line).strip()";
        var invalid = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-formula", "code", null, "code", code, "bad language");
        assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L, invalid));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "old-formula", "code", null, "code", code, "python");
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(0, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var savedBlocks = saved.pages().getFirst().blocks();
        assertEquals("y=2", savedBlocks.stream().filter(block -> "nearby-formula".equals(block.id())).findFirst().orElseThrow().latex());
        var resolved = savedBlocks.stream().filter(block -> "code".equals(block.type())).findFirst().orElseThrow();
        assertTrue(resolved.indexed());
        assertArrayEquals(rect, resolved.rect());
        assertNull(resolved.latex());
        assertEquals(code, resolved.cleanText());
        assertEquals(DocumentMarkdownWriter.fenced(code, "python"), resolved.markdown());
        assertTrue(saved.markdown().contains(resolved.markdown()));
        var review = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(true, review.get("canPublish"));
        assertEquals(old.text(), info.getTextContent());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void confirmingRecognizedCodeAtTheSameLocationReusesTheExistingCodeBlock() throws Exception {
        double[] rect = {10, 80, 100, 100};
        String code = "if first_id == second_id:";
        var old = withIndexedFormula(extraction("Published heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "existing-code", "f=1", rect);
        old = withIndexedFormula(old, "old-formula", "f=2", rect);
        old = withIndexedFormula(old, "old-duplicate", "f=3", rect);
        var candidate = extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        var page = candidate.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        blocks.add(new Block("existing-code", "code", code, code, 1, rect, page.width(), page.height(), .99,
                "accepted", true, -1, -1, 0, null, null, null, "已按原文更正为代码",
                DocumentMarkdownWriter.fenced(code, "python"), -1, -1, null));
        candidate = DocumentMarkdownWriter.render(new Extraction(candidate.status(), candidate.text(), candidate.chars(),
                candidate.error(), sourceRevision, candidate.pipelineVersion(), List.of(new Page(1, page.width(), page.height(),
                page.coordinateUnit(), page.method(), blocks)), candidate.report()));
        publish(old);
        store.savePendingScan(93L, source, candidate);

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, store.artifactRevision(candidate),
                store.artifactRevision(old), 1, "old-formula", "recognized", null, "code", code, "python");
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(1, result.get("remaining"));
        var duplicateDecision = new FileStorageService.PublishedFormulaResolution(sourceRevision, (String) result.get("artifactRevision"),
                store.artifactRevision(old), 1, "old-duplicate", "code", null, "code", code, "python");
        result = files.resolvePublishedFormula(93L, duplicateDecision);
        assertEquals(0, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var codeBlocks = saved.pages().getFirst().blocks().stream().filter(block -> "code".equals(block.type())).toList();
        assertEquals(1, codeBlocks.size());
        assertEquals("existing-code", codeBlocks.getFirst().id());
        assertEquals(DocumentMarkdownWriter.fenced(code, "python"), codeBlocks.getFirst().markdown());
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    @Test void correctingCodeAtTheStartOfAParagraphKeepsItsOriginalTextBelowTheCode() throws Exception {
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "legacy-code-marker", "m=4", new double[]{23, 88, 85, 99});
        String prefix = "python\nsource_value = choose(input_value)\nreturn source_value\n";
        String tail = "Next example is a plain paragraph.\nKeep [label] and <angle> literally.\n\nFollow-up\n---------";
        var candidate = withPlainParagraph(prefix + tail, new double[]{10, 73, 110, 145});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate);
        String publishedRevision = store.artifactRevision(old);
        double[] codeArea = {20, 78, 95, 105};
        double[] tailArea = {10, 114, 110, 145};
        String code = "source_value = choose(input_value)\nreturn source_value";
        var invalidOffset = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "legacy-code-marker", "code-region", null, "code", code, "python", "target-paragraph",
                List.of(), codeArea, prefix.length() + 1, tailArea);
        assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L, invalidOffset));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "legacy-code-marker", "code-region", null, "code", code, "python", "target-paragraph",
                List.of(), codeArea, prefix.length(), tailArea);
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(1, result.get("resolved"));
        assertEquals(0, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        assertEquals("Candidate heading", blocks.getFirst().cleanText());
        var first = blocks.get(1);
        assertEquals("code", first.type());
        assertEquals(DocumentMarkdownWriter.fenced(code, "python"), first.markdown());
        assertArrayEquals(codeArea, first.rect());
        var rest = blocks.get(2);
        assertEquals("target-paragraph", rest.id());
        assertEquals(tail, rest.cleanText());
        assertEquals(DocumentMarkdownWriter.inlineText(tail), rest.markdown());
        assertArrayEquals(tailArea, rest.rect());
        assertEquals(1, saved.text().split("return source_value", -1).length - 1);
        assertTrue(saved.text().contains("Next example is a plain paragraph."));
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        assertEquals(old.text(), info.getTextContent());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, decision));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void correctingAnEntireCodeParagraphResolvesOnlyTheOldMarkersCoveredByTheRegion() throws Exception {
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "first-marker", "f=1", new double[]{22, 92, 85, 102});
        old = withIndexedFormula(old, "second-marker", "g=2", new double[]{30, 127, 93, 138});
        old = withIndexedFormula(old, "unrelated-marker", "h=3", new double[]{28, 145, 95, 154});
        String code = "if first_id == second_id:\n    return True";
        var candidate = withPlainParagraph("if first_id == second_id:\nreturn True", new double[]{10, 85, 110, 133});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate);
        String publishedRevision = store.artifactRevision(old);
        double[] area = {10, 85, 112, 140};
        var unrelated = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "first-marker", "code-region", null, "code", code, "python", "target-paragraph",
                List.of("second-marker", "unrelated-marker"), area, null, null);
        assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L, unrelated));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var decision = new FileStorageService.PublishedFormulaResolution(sourceRevision, revision, publishedRevision,
                1, "first-marker", "code-region", null, "code", code, "python", "target-paragraph",
                List.of("second-marker"), area, null, null);
        var result = files.resolvePublishedFormula(93L, decision);
        assertEquals(2, result.get("resolved"));
        assertEquals(1, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        var codeBlock = blocks.get(1);
        assertEquals("target-paragraph", codeBlock.id());
        assertEquals("code", codeBlock.type());
        assertEquals(DocumentMarkdownWriter.fenced(code, "python"), codeBlock.markdown());
        assertArrayEquals(area, codeBlock.rect());
        assertEquals(2, blocks.stream().filter(DocumentBlockReview::isPublishedFormulaExclusion).count());
        var review = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        assertEquals(List.of("unrelated-marker"), ((List<?>) review.get("unpreservedFormulas")).stream()
                .map(item -> ((Map<?, ?>) item).get("blockId")).toList());
        assertEquals(old.text(), info.getTextContent());
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    private Extraction withPlainParagraph(String text, double[] area) {
        var base = extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        var page = base.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        blocks.add(new Block("target-paragraph", "para", text, text, page.page(), area,
                page.width(), page.height(), .99, "accepted", true, -1, -1, 0, null, null, null, null,
                DocumentMarkdownWriter.inlineText(text), -1, -1, null));
        return DocumentMarkdownWriter.render(new Extraction(base.status(), base.text(), base.chars(),
                base.error(), sourceRevision, base.pipelineVersion(), List.of(new Page(1, page.width(), page.height(),
                page.coordinateUnit(), page.method(), blocks)), base.report()));
    }

    @Test void linkingCodeAcrossPagesKeepsBothSourceAreasAndTheExactVerifiedIndentation() throws Exception {
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "unrelated-formula", "z=4", new double[]{15, 57, 95, 66});
        String firstCode = "def normalize(values):\n    total = len(values)";
        String verified = "    count = max(total, 1)\n    return [value / count for value in values]";
        double[] firstArea = {10, 102, 97, 146};
        double[] continuationArea = {16, 10, 107, 29};
        var candidate = codeContinuationCandidate(firstCode, firstArea, continuationArea);
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate);
        String publishedRevision = store.artifactRevision(old);
        var wrongPage = new FileStorageService.CodeContinuation(sourceRevision, revision, publishedRevision,
                1, "code-start", 3, "code-next", verified);
        assertThrows(IllegalArgumentException.class, () -> files.linkCodeContinuation(93L, wrongPage));
        var wrongBlock = new FileStorageService.CodeContinuation(sourceRevision, revision, publishedRevision,
                1, "code-start", 2, "next-text", verified);
        assertThrows(IllegalArgumentException.class, () -> files.linkCodeContinuation(93L, wrongBlock));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));

        var request = new FileStorageService.CodeContinuation(sourceRevision, revision, publishedRevision,
                1, "code-start", 2, "code-next", verified);
        var result = files.linkCodeContinuation(93L, request);
        assertEquals(1, result.get("remaining"));
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var start = saved.pages().getFirst().blocks().getFirst();
        var tail = saved.pages().getLast().blocks().getFirst();
        assertEquals("code-start", start.id());
        assertEquals("code-next", tail.id());
        assertEquals("code", start.type());
        assertEquals("code", tail.type());
        assertEquals(1, start.page());
        assertEquals(2, tail.page());
        assertArrayEquals(firstArea, start.rect());
        assertArrayEquals(continuationArea, tail.rect());
        assertEquals(result.get("groupId"), start.presentation().groupId());
        assertEquals(start.presentation(), tail.presentation());
        assertEquals("block", tail.presentation().placement());
        assertEquals(firstCode, start.cleanText());
        assertEquals(verified, tail.cleanText());
        assertEquals(DocumentMarkdownWriter.fenced(firstCode, "python"), start.markdown());
        assertEquals(DocumentMarkdownWriter.fenced(verified, "python"), tail.markdown());
        assertTrue(saved.markdown().contains(tail.markdown()));
        assertTrue(start.indexed() && tail.indexed() && start.end() < tail.start());
        assertEquals("Language tag", saved.pages().getFirst().blocks().getLast().cleanText());
        assertEquals("Following text", saved.pages().getLast().blocks().getLast().cleanText());
        assertEquals(old.text(), info.getTextContent());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.linkCodeContinuation(93L, request));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void linkingCodeRejectsAnAlignedLookingParagraphOutsideTheTopOfTheNextPage() throws Exception {
        var old = extraction("Published heading", PIPELINE_VERSION, null, false);
        var candidate = codeContinuationCandidate("def calculate():", new double[]{10, 102, 97, 146},
                new double[]{16, 49, 107, 65});
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate);
        var request = new FileStorageService.CodeContinuation(sourceRevision, revision, store.artifactRevision(old),
                1, "code-start", 2, "code-next", "    return 10");
        assertThrows(IllegalArgumentException.class, () -> files.linkCodeContinuation(93L, request));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    @Test void linkingTheBeginningOfAMixedParagraphPreservesTheNextExampleAndRecurringFooters() throws Exception {
        var old = extraction("Published heading", PIPELINE_VERSION, null, false);
        var base = codeContinuationCandidate("def total(values):\n    result = sum(values)", new double[]{10, 102, 97, 146},
                new double[]{16, 10, 107, 65});
        var first = base.pages().getFirst();
        var next = base.pages().getLast();
        var nextBlocks = new ArrayList<>(next.blocks());
        var firstBlocks = new ArrayList<>(first.blocks());
        String suffix = "Another example\nprint(values[0])";
        String prefix = "return resu1t\n";
        var mixed = new Block("code-next", "para", prefix + suffix, prefix + suffix, 2, new double[]{16, 10, 107, 65},
                120, 160, .99, "accepted", true, -1, -1);
        firstBlocks.add(new Block("page-number-a", "para", "34", "34", 1, new double[]{57, 153, 62, 157},
                120, 160, .99, "accepted", true, -1, -1));
        nextBlocks.set(0, mixed);
        nextBlocks.add(new Block("page-number-b", "para", "35", "35", 2, new double[]{57, 153, 62, 157},
                120, 160, .99, "accepted", true, -1, -1));
        var candidate = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", firstBlocks), new Page(2, 120, 160, "pt", "ocr", nextBlocks)),
                base.report()));
        publish(old);
        store.savePendingScan(93L, source, candidate);
        String revision = store.artifactRevision(candidate);
        String publishedRevision = store.artifactRevision(old);
        double[] codeArea = {16, 10, 103, 21};
        double[] remainderArea = {16, 31, 107, 65};
        var unsafe = new FileStorageService.CodeContinuation(sourceRevision, revision, publishedRevision,
                1, "code-start", 2, "code-next", "    return result", prefix.length() - 2, codeArea, remainderArea);
        assertThrows(IllegalArgumentException.class, () -> files.linkCodeContinuation(93L, unsafe));
        assertEquals(revision, store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));
        var repair = new FileStorageService.CodeContinuation(sourceRevision, revision, publishedRevision,
                1, "code-start", 2, "code-next", "    return result", prefix.length(), codeArea, remainderArea);
        files.linkCodeContinuation(93L, repair);
        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getLast().blocks();
        assertEquals("    return result", blocks.get(0).cleanText());
        assertArrayEquals(codeArea, blocks.get(0).rect());
        assertEquals(saved.pages().getFirst().blocks().getFirst().presentation(), blocks.get(0).presentation());
        assertEquals(suffix, blocks.get(1).cleanText());
        assertArrayEquals(remainderArea, blocks.get(1).rect());
        assertEquals("34", saved.pages().getFirst().blocks().getLast().cleanText());
        assertEquals("35", blocks.getLast().cleanText());
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    private Extraction codeContinuationCandidate(String firstCode, double[] firstArea, double[] continuationArea) {
        String sourceTail = "count = max(total, 1)\nreturn [value / count for value in values]";
        var first = new Block("code-start", "code", firstCode, firstCode, 1, firstArea,
                120, 160, .99, "accepted", true, -1, -1, 0, null, null, null, null,
                DocumentMarkdownWriter.fenced(firstCode, "python"), -1, -1, null);
        var badge = new Block("code-label", "para", "Language tag", "Language tag", 1,
                new double[]{99, 95, 117, 103}, 120, 160, .99, "accepted", true, -1, -1);
        var next = new Block("code-next", "para", sourceTail, sourceTail, 2, continuationArea,
                120, 160, .99, "accepted", true, -1, -1);
        var following = new Block("next-text", "para", "Following text", "Following text", 2,
                new double[]{16, 72, 107, 86}, 120, 160, .99, "accepted", true, -1, -1);
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1, 120, 160, "pt", "ocr", List.of(first, badge)),
                        new Page(2, 120, 160, "pt", "ocr", List.of(next, following))),
                new QualityReport(2, 2, 0, 0, .99, List.of(), false, false)));
    }

    @Test void keepingAnOldBracketedFormulaReplacesTheAlignedLiteralParagraphInPlace() throws Exception {
        double[] oldRect = {10, 80, 110, 115};
        String latex = "[ h_{l+1} = h_l + \\text{Layer}(h_l) \\quad (\\text{或 Post-Norm 形式}) ]";
        String literal = "[h_{l+1} =h_I + \\text{Layer}(h_I) \\quad(\\text{或Post-Norm形式})]";
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "old-equation", latex, oldRect);
        var candidate = withLiteralFormulaBlock(extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false),
                "misread-para", "para", literal, new double[]{14, 82, 106, 100});
        candidate = withLiteralFormulaBlock(candidate, "elsewhere-example", "code", literal, new double[]{14, 128, 106, 144});
        publish(old);
        store.savePendingScan(93L, source, candidate);

        var item = literalFormulaReviewItem();
        assertEquals(literal, item.get("candidateLiteralText"));
        assertEquals("misread-para", item.get("candidateBlockId"));
        assertFalse(item.containsKey("candidateLatex"));
        assertEquals(true, item.get("canUsePublished"));
        assertEquals(false, item.get("canUseCandidate"));
        assertEquals(false, item.get("canBulkRetain"));
        var request = new FileStorageService.PublishedFormulaResolution(sourceRevision, store.artifactRevision(candidate),
                store.artifactRevision(old), 1, "old-equation", "published", null);
        assertEquals(0, files.resolvePublishedFormula(93L, request).get("remaining"));

        var saved = store.readPendingScan(93L, source).orElseThrow();
        var blocks = saved.pages().getFirst().blocks();
        assertEquals(3, blocks.size());
        var formula = blocks.get(1);
        assertEquals("misread-para", formula.id());
        assertEquals("formula", formula.type());
        assertEquals(latex, formula.latex());
        assertArrayEquals(oldRect, formula.rect());
        assertTrue(formula.indexed());
        assertEquals("elsewhere-example", blocks.get(2).id());
        assertEquals("code", blocks.get(2).type());
        assertEquals(DocumentMarkdownWriter.fenced(literal, "latex"), blocks.get(2).markdown());
        assertEquals(true, ((Map<?, ?>) files.markdownOf(93L).get("retrievalReview")).get("canPublish"));
        assertEquals(old.text(), info.getTextContent());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> files.resolvePublishedFormula(93L, request));
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    @Test void literalFormulaReplacementRequiresOneWholeUniqueParagraphWithoutConflictingFormulas() throws Exception {
        double[] oldRect = {10, 76, 110, 111};
        double[] nearRect = {14, 81, 106, 99};
        String latex = "[ f_{l+1}=f_l + \\text{Scale Up}(f_l) ]";
        var old = withIndexedFormula(extraction("Published heading", PIPELINE_VERSION, null, false),
                "old-equation", latex, oldRect);
        var base = extraction("Candidate heading", STRUCTURED_PIPELINE_VERSION, null, false);
        publish(old);
        var match = withLiteralFormulaBlock(base, "literal", "para", latex, nearRect);
        var duplicate = withLiteralFormulaBlock(match, "duplicate", "para", latex, nearRect);
        var overlapping = withIndexedFormula(match, "overlap", "x=7", nearRect);
        for (var ambiguous : List.of(duplicate, overlapping)) {
            store.savePendingScan(93L, source, ambiguous);
            var item = literalFormulaReviewItem();
            assertFalse(item.containsKey("candidateLiteralText"));
            assertEquals(false, item.get("canUsePublished"));
            assertEquals(false, item.get("canBulkRetain"));
            var request = new FileStorageService.PublishedFormulaResolution(sourceRevision, store.artifactRevision(ambiguous),
                    store.artifactRevision(old), 1, "old-equation", "published", null);
            assertThrows(IllegalArgumentException.class, () -> files.resolvePublishedFormula(93L, request));
            assertEquals(store.artifactRevision(ambiguous), store.artifactRevision(store.readPendingScan(93L, source).orElseThrow()));
        }
        var mismatches = List.of(
                withLiteralFormulaBlock(base, "fenced", "code", latex, nearRect),
                withLiteralFormulaBlock(base, "neighbor", "para", latex, new double[]{14, 118, 106, 136}),
                withLiteralFormulaBlock(base, "larger", "para", "Example: " + latex, nearRect),
                withLiteralFormulaBlock(base, "changed-op", "para", latex.replace('+', '-'), nearRect),
                withLiteralFormulaBlock(base, "changed-label", "para", latex.replace("Scale Up", "ScaleUp"), nearRect));
        for (var mismatch : mismatches) {
            store.savePendingScan(93L, source, mismatch);
            assertFalse(literalFormulaReviewItem().containsKey("candidateLiteralText"));
        }
        verifyNoInteractions(events);
    }

    private Map<?, ?> literalFormulaReviewItem() {
        var review = (Map<?, ?>) files.markdownOf(93L).get("retrievalReview");
        return (Map<?, ?>) ((List<?>) review.get("unpreservedFormulas")).getFirst();
    }

    private Extraction withLiteralFormulaBlock(Extraction input, String id, String type, String text, double[] rect) {
        var page = input.pages().getFirst();
        var blocks = new ArrayList<>(page.blocks());
        String markdown = "code".equals(type) ? DocumentMarkdownWriter.fenced(text, "latex")
                : DocumentMarkdownWriter.inlineText(text);
        blocks.add(new Block(id, type, text, text, page.page(), rect, page.width(), page.height(), .99,
                "accepted", true, -1, -1, 0, null, null, null, null, markdown, -1, -1, null));
        return DocumentMarkdownWriter.render(new Extraction(input.status(), input.text(), input.chars(), input.error(),
                input.sourceSha256(), input.pipelineVersion(), List.of(new Page(page.page(), page.width(), page.height(),
                page.coordinateUnit(), page.method(), blocks)), input.report()));
    }

    private static boolean hasColor(BufferedImage image, Color color) {
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == color.getRGB()) return true;
            }
        }
        return false;
    }
}
