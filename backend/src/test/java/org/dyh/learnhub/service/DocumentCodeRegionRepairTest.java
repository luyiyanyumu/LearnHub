package org.dyh.learnhub.service;

import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.dyh.learnhub.service.DocumentIngestionService.PIPELINE_VERSION;
import static org.dyh.learnhub.service.DocumentIngestionService.STRUCTURED_PIPELINE_VERSION;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentCodeRegionRepairTest {
    private static final long ID = 42L;
    @TempDir Path work;
    private String previousDirectory;
    private String sourceRevision;
    private Path source;
    private FileInfo info;
    private FileInfoMapper mapper;
    private ApplicationEventPublisher events;
    private FileStorageService service;
    private final DocumentExtractionStore store = new DocumentExtractionStore();

    @BeforeEach void setUp() throws Exception {
        previousDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        source = Files.createDirectories(work.resolve("uploads")).resolve("source.pdf");
        Files.writeString(source, "Synthetic original for revision pinning");
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info = new FileInfo();
        info.setId(ID);
        info.setExt("pdf");
        info.setStoreName("source.pdf");
        info.setOriginName("Synthetic code sample");
        info.setTextStatus("ok");
        mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(ID)).thenReturn(info);
        events = mock(ApplicationEventPublisher.class);
        service = new FileStorageService(mapper, null, mock(DocumentTextService.class), null, null, null, events, null, null, null);
    }

    @AfterEach void restoreDirectory() { System.setProperty("user.dir", previousDirectory); }

    @Test void repairsThreePageCodeAndPreservesTheExactAdjacentProseInOnePendingRevision() throws Exception {
        String firstCode = "def select(values):\n    selected = []";
        String secondCode = "    for value in values:\n        selected.append(value)";
        String thirdCode = "    return selected";
        String firstOcr = "def select(values):\nselected = []\n";
        String context = "Result in [range].";
        var old = extraction(PIPELINE_VERSION, page(1,
                paragraph(1, "p1-title", "Published heading", new double[]{10, 5, 108, 20}),
                formula(1, "old-mistake", "x=2", new double[]{16, 103, 100, 122}, true)),
                page(2, paragraph(2, "p2-old", "Published page two", new double[]{10, 30, 106, 50})),
                page(3, paragraph(3, "p3-old", "Published page three", new double[]{10, 30, 106, 50})));
        var candidate = extraction(STRUCTURED_PIPELINE_VERSION, page(1,
                paragraph(1, "p1-title", "Candidate heading", new double[]{10, 5, 108, 20}),
                paragraph(1, "p1-mixed", context + "\n" + firstOcr, new double[]{12, 83, 108, 150}),
                paragraph(1, "p1-printed-page", "41", new double[]{55, 154, 65, 159})),
                page(2, formula(2, "p2-mistake", "y=7", new double[]{12, 9, 108, 152}, false),
                        new Block("p2-printed-page", "para", "42", "42", 2, new double[]{56, 154, 64, 158},
                                120, 160, .99, "page_furniture", false, -1, -1)),
                page(3, paragraph(3, "p3-code", "return selected", new double[]{12, 10, 107, 38}),
                        paragraph(3, "p3-neighbor", "Neighboring material", new double[]{12, 63, 107, 77}),
                        paragraph(3, "p3-printed-page", "43", new double[]{55, 154, 65, 159})));
        publish(old, candidate);
        var request = repair(old, candidate, List.of(
                new FileStorageService.CodeRegionEdit(1, List.of("p1-mixed"),
                        List.of(new FileStorageService.CodeRegionPart("preserve", null, null, new double[]{12, 83, 108, 94},
                                        null, "p1-mixed", 0, context.length()),
                                code(firstCode, new double[]{12, 96, 108, 150}, "chain")),
                        List.of("old-mistake")),
                new FileStorageService.CodeRegionEdit(2, List.of("p2-mistake"),
                        List.of(code(secondCode, new double[]{12, 9, 108, 152}, "chain")), null),
                new FileStorageService.CodeRegionEdit(3, List.of("p3-code"),
                        List.of(code(thirdCode, new double[]{12, 10, 107, 38}, "chain")), null)));

        var preview = service.repairCodeRegions(ID, new FileStorageService.CodeRegionRepair(request.sourceRevision(),
                request.artifactRevision(), request.publishedArtifactRevision(), request.edits(), true));
        assertEquals(true, preview.get("validateOnly"));
        assertEquals(request.artifactRevision(), preview.get("artifactRevision"));
        assertEquals(store.artifactRevision(candidate), store.artifactRevision(store.readPendingScan(ID, source).orElseThrow()));

        var result = service.repairCodeRegions(ID, request);

        assertEquals(3, result.get("repaired"));
        assertEquals(1, result.get("resolved"));
        assertEquals(0, result.get("remaining"));
        var saved = store.readPendingScan(ID, source).orElseThrow();
        var code = saved.pages().stream().flatMap(page -> page.blocks().stream())
                .filter(block -> "code".equals(block.type())).toList();
        assertEquals(List.of(firstCode, secondCode, thirdCode), code.stream().map(Block::cleanText).toList());
        assertEquals(List.of(1, 2, 3), code.stream().map(Block::page).toList());
        assertTrue(code.stream().allMatch(block -> block.presentation().groupId().equals(code.getFirst().presentation().groupId())));
        assertTrue(code.stream().allMatch(block -> saved.markdown().substring(block.markdownStart(), block.markdownEnd())
                .equals(block.markdown())));
        assertArrayEquals(new double[]{12, 10, 107, 38}, code.getLast().rect());
        assertEquals(context, saved.pages().getFirst().blocks().stream().filter(block -> "p1-mixed".equals(block.id()))
                .findFirst().orElseThrow().cleanText());
        assertEquals("Neighboring material", saved.pages().getLast().blocks().stream().filter(block -> "p3-neighbor".equals(block.id()))
                .findFirst().orElseThrow().cleanText());
        assertEquals("43", saved.pages().getLast().blocks().getLast().cleanText());
        assertEquals(old.text(), info.getTextContent());
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> service.repairCodeRegions(ID, request));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    @Test void rejectsAnIncompleteOrDuplicateReplacementWithoutSavingEarlierEdits() throws Exception {
        var left = paragraph(1, "left", "code snippet", new double[]{12, 20, 108, 55});
        var right = paragraph(2, "right", "code snippet\nUnchanged prose", new double[]{12, 20, 108, 75});
        var old = extraction(PIPELINE_VERSION, page(1, left), page(2, right));
        var candidate = extraction(STRUCTURED_PIPELINE_VERSION, page(1, left), page(2, right));
        publish(old, candidate);
        var valid = new FileStorageService.CodeRegionEdit(1, List.of("left"),
                List.of(code("x = 4", new double[]{12, 20, 108, 55}, null)), null);
        var incomplete = new FileStorageService.CodeRegionEdit(2, List.of("right"),
                List.of(code("x = 4", new double[]{12, 20, 108, 49}, null)), null);
        assertThrows(IllegalArgumentException.class, () -> service.repairCodeRegions(ID, repair(old, candidate, List.of(valid, incomplete))));
        assertThrows(IllegalArgumentException.class, () -> service.repairCodeRegions(ID, repair(old, candidate, List.of(valid, valid))));
        assertEquals(store.artifactRevision(candidate), store.artifactRevision(store.readPendingScan(ID, source).orElseThrow()));
        verify(mapper, never()).updateById(any(FileInfo.class));
    }

    private FileStorageService.CodeRegionRepair repair(Extraction old, Extraction candidate,
            List<FileStorageService.CodeRegionEdit> edits) {
        return new FileStorageService.CodeRegionRepair(sourceRevision, store.artifactRevision(candidate), store.artifactRevision(old), edits);
    }

    private void publish(Extraction old, Extraction candidate) throws Exception {
        store.save(ID, source, old);
        info.setTextContent(old.text());
        store.savePendingScan(ID, source, candidate);
    }

    private Extraction extraction(String pipeline, Page... pages) {
        return DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision, pipeline, List.of(pages),
                new QualityReport(pages.length, pages.length, 0, 0, null, List.of(), false, false)));
    }

    private static Page page(int page, Block... blocks) { return new Page(page, 120, 160, "pt", "ocr", List.of(blocks)); }

    private static Block paragraph(int page, String id, String text, double[] area) {
        return new Block(id, "para", text, text, page, area, 120, 160, .99, "accepted", true, -1, -1);
    }

    private static Block formula(int page, String id, String latex, double[] area, boolean indexed) {
        return new Block(id, "formula", latex, latex, page, area, 120, 160, .99, indexed ? "accepted" : "non_text",
                indexed, -1, -1, 0, null, latex, indexed ? "recognized" : "needs_review", null);
    }

    private static FileStorageService.CodeRegionPart code(String text, double[] area, String key) {
        return new FileStorageService.CodeRegionPart("code", text, "python", area, key, null, null, null);
    }
}
