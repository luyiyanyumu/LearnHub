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

import static org.dyh.learnhub.service.DocumentIngestionService.STRUCTURED_PIPELINE_VERSION;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentTableRegionRepairTest {
    private static final long ID = 47L;
    private static final String PENDING = "表格结构待核对，已保留可用文字与坐标";
    @TempDir Path directory;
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
        System.setProperty("user.dir", directory.toString());
        source = Files.createDirectories(directory.resolve("uploads")).resolve("table-source.pdf");
        Files.writeString(source, "Synthetic original table source");
        sourceRevision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
        info = new FileInfo();
        info.setId(ID);
        info.setExt("pdf");
        info.setStoreName("table-source.pdf");
        info.setOriginName("Synthetic table example");
        info.setTextStatus("ok");
        mapper = mock(FileInfoMapper.class);
        when(mapper.selectById(ID)).thenReturn(info);
        events = mock(ApplicationEventPublisher.class);
        service = new FileStorageService(mapper, null, mock(DocumentTextService.class), null, null, null, events, null, null, null);
    }

    @AfterEach void restoreDirectory() { System.setProperty("user.dir", previousDirectory); }

    @Test void repairsPublishedCellsWithEscapedMarkupAndKeepsUnresolvedPagesPartial() throws Exception {
        var input = published();
        String revision = store.artifactRevision(input);
        var edit = new FileStorageService.TableRegionEdit(1, List.of("line1", "line2"), new double[]{18, 26, 114, 81},
                List.of(List.of("Sample A", "Sample B"), List.of("a|b", "<script>literal</script>\nnext line")), true);
        var preview = service.repairTableRegions(ID, new FileStorageService.TableRegionRepair("published", sourceRevision,
                revision, List.of(edit), List.of(1), true));
        assertEquals(true, preview.get("validateOnly"));
        assertEquals(revision, preview.get("artifactRevision"));
        assertEquals(revision, store.artifactRevision(store.read(ID, source, input.text()).orElseThrow()));
        verify(mapper, never()).updateById(any(FileInfo.class));

        var result = service.repairTableRegions(ID, new FileStorageService.TableRegionRepair("published", sourceRevision,
                revision, List.of(edit), List.of(1), false));
        var saved = store.read(ID, source, info.getTextContent()).orElseThrow();
        assertEquals(result.get("artifactRevision"), store.artifactRevision(saved));
        assertEquals(List.of("caption", "line1", "after"), saved.pages().getFirst().blocks().stream().map(Block::id).toList());
        var table = saved.pages().getFirst().blocks().get(1);
        assertEquals("table", table.type());
        assertArrayEquals(edit.rect(), table.rect());
        assertTrue(table.indexed());
        assertTrue(table.markdown().contains("<th>Sample A</th>"));
        assertTrue(table.markdown().contains("<td>a|b</td>"));
        assertTrue(table.markdown().contains("&lt;script&gt;literal&lt;/script&gt;<br>next line"));
        assertTrue(saved.text().contains("Original caption"));
        assertTrue(saved.text().contains("Trailing source text"));
        assertFalse(saved.text().contains("Unreliable source fragments"));
        assertTrue(saved.report().partial());
        assertEquals(List.of("第 1 页表格结构已对照原文修正", "第 2 页" + PENDING), saved.report().warnings());

        var verified = service.repairTableRegions(ID, new FileStorageService.TableRegionRepair("published", sourceRevision,
                (String) result.get("artifactRevision"), List.of(), List.of(2), false));
        assertEquals(false, verified.get("partial"));
        var finalVersion = store.read(ID, source, info.getTextContent()).orElseThrow();
        assertEquals(List.of("第 1 页表格结构已对照原文修正", "第 2 页表格结构已对照原文核对"), finalVersion.report().warnings());
        assertEquals("Second page text", finalVersion.pages().getLast().blocks().getFirst().cleanText());
        assertFalse(finalVersion.report().partial());
    }

    @Test void overlappingOrMalformedReplacementLeavesTheWholePublishedArtifactUntouched() throws Exception {
        var input = published();
        String revision = store.artifactRevision(input);
        var invalid = new FileStorageService.TableRegionEdit(1, List.of("line1", "line2"), new double[]{0, 4, 116, 81},
                List.of(List.of("Example", "Value"), List.of("Alpha", "12")), true);
        assertThrows(IllegalArgumentException.class, () -> service.repairTableRegions(ID,
                new FileStorageService.TableRegionRepair("published", sourceRevision, revision, List.of(invalid), List.of(1), false)));
        var uneven = new FileStorageService.TableRegionEdit(1, List.of("line1", "line2"), new double[]{18, 26, 114, 81},
                List.of(List.of("Example", "Value"), List.of("Alpha")), false);
        assertThrows(IllegalArgumentException.class, () -> service.repairTableRegions(ID,
                new FileStorageService.TableRegionRepair("published", sourceRevision, revision, List.of(uneven), List.of(1), true)));
        assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class, () -> service.repairTableRegions(ID,
                new FileStorageService.TableRegionRepair("published", sourceRevision, "a".repeat(64), List.of(), List.of(2), false)));
        assertEquals(revision, store.artifactRevision(store.read(ID, source, info.getTextContent()).orElseThrow()));
        verify(mapper, never()).updateById(any(FileInfo.class));
        verifyNoInteractions(events);
    }

    private Extraction published() throws Exception {
        var first = new Page(1, 120, 160, "pt", "ocr", List.of(
                paragraph(1, "caption", "Original caption", new double[]{12, 6, 106, 22}),
                paragraph(1, "line1", "Unreliable source fragments", new double[]{18, 32, 78, 45}),
                paragraph(1, "line2", "Split OCR cell", new double[]{18, 52, 51, 66}),
                paragraph(1, "after", "Trailing source text", new double[]{12, 97, 106, 118})));
        var second = new Page(2, 120, 160, "pt", "ocr", List.of(
                paragraph(2, "text", "Second page text", new double[]{12, 6, 106, 22})));
        var value = DocumentMarkdownWriter.render(new Extraction("ok", "", 0, null, sourceRevision,
                STRUCTURED_PIPELINE_VERSION, List.of(first, second),
                new QualityReport(2, 2, 2, 0, null, List.of("第 1 页" + PENDING, "第 2 页" + PENDING), false, true)));
        store.save(ID, source, value);
        info.setTextContent(value.text());
        return value;
    }

    private static Block paragraph(int page, String id, String text, double[] rect) {
        return new Block(id, "para", text, text, page, rect, 120, 160, .99, "accepted", true, -1, -1);
    }
}
