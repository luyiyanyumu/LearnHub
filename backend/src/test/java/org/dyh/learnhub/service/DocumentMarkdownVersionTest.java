package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.common.KnowledgeChangedEvent;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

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
import java.util.zip.ZipInputStream;

import static org.dyh.learnhub.service.DocumentIngestionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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
        for (var version : List.of("latest", "published")) {
            var retrieval = (Map<?, ?>) files.markdownOf(93L, version, null, null).get("retrievalReview");
            assertEquals(4L, retrieval.get("excludedOtherCount"));
            assertEquals(false, retrieval.get("canPublish"));
        }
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

    @Test void rerecognizingASharedAreaPreviewsOnePublishedCropAndStoresOnlyTheConfirmedFormula() throws Exception {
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
            pdf.save(source.toFile());
        }
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info.setSize(Files.size(source));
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

        var result = files.resolvePublishedFormula(93L, new FileStorageService.PublishedFormulaResolution(sourceRevision,
                revision, publishedRevision, 1, "old-first", "recognized", preview.content()));
        assertEquals(1, result.get("remaining"));
        var savedBlocks = store.readPendingScan(93L, source).orElseThrow().pages().getFirst().blocks();
        assertTrue(savedBlocks.stream().anyMatch(block -> "shared-candidate".equals(block.id()) && "x+y=9".equals(block.latex())));
        var resolved = savedBlocks.stream().filter(block -> preview.content().equals(block.latex())).findFirst().orElseThrow();
        assertArrayEquals(firstRect, resolved.rect());
        assertTrue(resolved.indexed());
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

    private static boolean hasColor(BufferedImage image, Color color) {
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == color.getRGB()) return true;
            }
        }
        return false;
    }
}
