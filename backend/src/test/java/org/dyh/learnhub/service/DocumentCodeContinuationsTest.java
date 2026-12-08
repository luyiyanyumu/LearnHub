package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DocumentCodeContinuationsTest {
    private static final String SOURCE = "a".repeat(64);
    private static final String START = "def select(items):\n    chosen = []\n    for item in items:\n        chosen.append(item)";
    private static final String NEXT = "    if not chosen:\n        return []\n    return chosen\n# End of the example";
    @TempDir Path temp;

    @Test void groupsAContinuedPythonSuiteWithoutChangingEitherSourceFragment() {
        var left = code(1, "left", START, "python", new double[]{44, 650, 530, 787});
        var footer = body(1, "number", "75", "para", "empty", false, new double[]{280, 817, 306, 833});
        var right = code(2, "right", NEXT, "python", new double[]{56, 44, 442, 184});
        var heading = body(2, "heading", "A following example", "heading", "accepted", true, new double[]{40, 218, 401, 233});
        List<Page> pages = List.of(page(1, left, footer), page(2, right, heading));

        var grouped = DocumentCodeContinuations.group(pages, SOURCE);

        var start = grouped.getFirst().blocks().getFirst();
        var tail = grouped.getLast().blocks().getFirst();
        assertNotNull(start.presentation());
        assertEquals("block", start.presentation().placement());
        assertEquals(start.presentation(), tail.presentation());
        assertTrue(start.presentation().groupId().matches("code-continuation-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"));
        assertEquals(start.presentation(), DocumentCodeContinuations.group(pages, SOURCE).getFirst().blocks().getFirst().presentation());
        assertEquals(grouped, DocumentCodeContinuations.group(grouped, SOURCE));
        assertArrayEquals(left.rect(), start.rect());
        assertArrayEquals(right.rect(), tail.rect());
        assertEquals(left.markdown(), start.markdown());
        assertEquals(right.markdown(), tail.markdown());
        assertEquals(NEXT, tail.cleanText());
        assertSame(footer, grouped.getFirst().blocks().getLast());
        assertSame(heading, grouped.getLast().blocks().getLast());
    }

    @Test void keepsIndependentSnippetsAndInterruptedBoundariesSeparate() {
        double[] edge = {44, 650, 530, 787};
        double[] nextEdge = {56, 44, 442, 184};
        var left = code(1, "left", START, "python", edge);
        var right = code(2, "right", NEXT, "python", nextEdge);
        assertSeparate(page(1, left), page(2, code(2, "new-function", "def fresh():\n    return 2", "python", nextEdge)));
        assertSeparate(page(1, left), page(2, code(2, "other-language", NEXT, "javascript", nextEdge)));
        assertSeparate(page(1, left), page(2, code(2, "other-column", NEXT, "python", new double[]{300, 44, 590, 184})));
        assertSeparate(page(1, left), page(2, code(2, "too-low", NEXT, "python", new double[]{56, 180, 442, 260})));
        assertSeparate(page(1, left), page(3, code(3, "gap", NEXT, "python", nextEdge)));
        assertSeparate(page(1, left), page(2,
                body(2, "intro", "Second example", "heading", "accepted", true, new double[]{44, 12, 420, 31}),
                right));
        assertSeparate(page(1, code(1, "finished", "def select(items):\n    return list(items)", "python", edge)),
                page(2, right));
        assertSeparate(page(1, left), page(2, code(2, "relative-only", "chosen.append(3)\nreturn chosen", "python", nextEdge)));
    }

    @Test void anExplicitOpenDelimiterMayContinueAtColumnZero() {
        var left = code(1, "open", "values = [\n    1,\n    2,", "python", new double[]{44, 675, 411, 785});
        var right = code(2, "close", "]\nprint(values)", "python", new double[]{44, 43, 402, 179});
        var pages = DocumentCodeContinuations.group(List.of(page(1, left), page(2, right)), SOURCE);

        assertNotNull(pages.getFirst().blocks().getFirst().presentation());
        assertEquals(pages.getFirst().blocks().getFirst().presentation(), pages.getLast().blocks().getFirst().presentation());
    }

    @Test void successiveEpubIllustrationsFormOneListingAcrossChaptersAndRetainBothSources() {
        Block left = illustration(1, "first", "int run(void) {\n    if (ready) {", "c");
        Block middle = illustration(1, "middle", "        log(\"} inside a string\");\n    } /* { */", "");
        Block tail = illustration(2, "tail", "    return 7;\n}", "");
        var first = chapter(1, figure(left), left, figure(middle), middle);
        var second = chapter(2, figure(tail), tail);
        var result = DocumentCodeContinuations.groupReflowablePages(List.of(first, second), SOURCE);
        var code = List.of(result.getFirst().blocks().get(1), result.getFirst().blocks().get(3), result.getLast().blocks().get(1));
        assertNotNull(code.getFirst().presentation().groupId());
        assertEquals(1L, code.stream().map(b -> b.presentation().groupId()).distinct().count());
        assertEquals(tail.presentation().sourceRef(), code.getLast().presentation().sourceRef());
        assertEquals(tail.cleanText(), code.getLast().cleanText());
        assertFalse(code.getLast().indexed());
        assertSame(first.blocks().getFirst(), result.getFirst().blocks().getFirst());
        assertEquals(result, DocumentCodeContinuations.groupReflowablePages(result, SOURCE));

        var edit = illustration(2, "tail", "int other(void) { return 3; }", "c");
        var changed = DocumentCodeContinuations.groupReflowablePages(List.of(result.getFirst(), chapter(2, figure(edit), edit)), SOURCE);
        assertNull(changed.getFirst().blocks().get(1).presentation().groupId());
        assertNull(changed.getLast().blocks().getLast().presentation().groupId());
    }

    @Test void separateFilesInterveningTextAndConflictingLanguagesRemainSeparate() {
        Block closed = illustration(1, "a", "int one(void) { return 1; }", "c");
        Block open = illustration(1, "a", "int one(void) {", "c");
        Block nextFile = illustration(2, "b", "// next.c\nint two(void) { return 2; }", "");
        Block tail = illustration(2, "b", "return 2;\n}", "");
        var first = chapter(1, figure(open), open);
        var heading = body(2, "h", "Next exercise", "heading", "accepted", true, null);
        assertNoChapterJoin(chapter(1, figure(closed), closed), chapter(2, figure(nextFile), nextFile));
        assertNoChapterJoin(first, chapter(2, figure(nextFile), nextFile));
        assertNoChapterJoin(first, chapter(2, heading, figure(tail), tail));
        var js = illustration(2, "b", "return 2;\n}", "javascript");
        assertNoChapterJoin(first, chapter(2, figure(js), js));
        assertNoChapterJoin(first, chapter(3, figure(tail), tail));
    }

    @Test void cListingAtTheEdgesOfPhysicalPagesKeepsItsLocations() {
        var left = code(4, "decl", "int f(int n) { /* } */\n    if (n) {", "c", new double[]{42,660,500,785});
        var right = code(5, "end", "        return 1;\n    }\n    return 0;\n}", "", new double[]{42,42,500,148});
        var result = DocumentCodeContinuations.group(List.of(page(4,left), page(5,right)), SOURCE);
        assertNotNull(result.getFirst().blocks().getFirst().presentation());
        assertEquals(result.getFirst().blocks().getFirst().presentation(), result.getLast().blocks().getFirst().presentation());
        assertArrayEquals(right.rect(), result.getLast().blocks().getFirst().rect());
    }

    private static void assertNoChapterJoin(Page first, Page second) {
        var grouped = DocumentCodeContinuations.groupReflowablePages(List.of(first, second), SOURCE);
        assertTrue(grouped.stream().flatMap(p -> p.blocks().stream()).filter(b -> "code".equals(b.type()))
                .allMatch(b -> b.presentation().groupId() == null));
    }

    private static Page chapter(int number, Block... blocks) {
        return new Page(number, 0, 0, "chapter", "text", List.of(blocks));
    }

    private static Block illustration(int page, String id, String text, String language) {
        String src = "assets/" + id + ".png";
        return new Block(id + "-local-scan", "code", text, text, page, null, 0, 0, .87, "local_scan_review",
                false,-1,-1,0,src,null,null,null,DocumentMarkdownWriter.fenced(text,language),-1,-1,
                new DocumentIngestionService.Presentation(null,"block",null,null,null,"local-scan:epub-image-v1:" + src));
    }

    private static Block figure(Block marker) {
        return new Block(DocumentMediaProcessor.localScanParent(marker), "figure", "", "", marker.page(),null,0,0,
                null,"non_text",false,-1,-1,0,marker.src(),null,null,null,null,-1,-1,null);
    }

    @Test void structuredPdfSnapshotKeepsBothCodeRangesInTheFinalMarkdown() throws Exception {
        Path source = temp.resolve("two-page-code.pdf");
        try (var pdf = new PDDocument()) {
            for (int i = 0; i < 2; i++) {
                var page = new PDPage(new PDRectangle(300, 400));
                pdf.addPage(page);
                try (var paint = new PDPageContentStream(pdf, page)) {
                    paint.addRect(14, 20, 150, 40);
                    paint.fill();
                }
            }
            pdf.save(source.toFile());
        }
        var structure = mock(DocumentStructureClient.class);
        when(structure.configured()).thenReturn(true);
        var calls = new AtomicInteger();
        when(structure.recognize(any(), any())).thenAnswer(request -> {
            byte[] png = request.getArgument(0);
            var image = ImageIO.read(new ByteArrayInputStream(png));
            int width = image.getWidth(), height = image.getHeight();
            boolean start = calls.getAndIncrement() == 0;
            var region = new double[]{width * .08, height * (start ? .73 : .05),
                    width * .88, height * (start ? .94 : .22)};
            var code = new DocumentStructureClient.Block("code", start ? START : NEXT, region, .99, 0, List.of(), "", "python");
            return new DocumentStructureClient.Result(width, height, List.of(code), List.of());
        });
        var ingestion = new DocumentIngestionService(new PdfLayoutExtractor(), mock(DocumentOcrClient.class), structure);
        try {
            var rendered = DocumentMarkdownWriter.render(ingestion.extractStructured(source, "pdf"));
            assertEquals(2, calls.get());
            var left = rendered.pages().getFirst().blocks().getFirst();
            var right = rendered.pages().getLast().blocks().getFirst();
            assertNotNull(left.presentation());
            assertEquals(left.presentation(), right.presentation());
            assertEquals(1, left.page());
            assertEquals(2, right.page());
            assertEquals(left.markdown(), rendered.markdown().substring(left.markdownStart(), left.markdownEnd()));
            assertEquals(right.markdown(), rendered.markdown().substring(right.markdownStart(), right.markdownEnd()));
            assertTrue(left.markdownEnd() < right.markdownStart());
        } finally { ingestion.close(); }
    }

    private static void assertSeparate(Page first, Page second) {
        assertTrue(DocumentCodeContinuations.group(List.of(first, second), SOURCE).stream()
                .flatMap(page -> page.blocks().stream()).noneMatch(block -> block.presentation() != null));
    }

    private static Page page(int number, Block... blocks) {
        return new Page(number, 600, 840, "pt", "ocr", List.of(blocks));
    }

    private static Block code(int page, String id, String code, String language, double[] rect) {
        return new Block(id, "code", code, code, page, rect, 600, 840, .99, "accepted",
                true, -1, -1, 0, null, null, null, null, DocumentMarkdownWriter.fenced(code, language), -1, -1, null);
    }

    private static Block body(int page, String id, String text, String type, String quality, boolean indexed, double[] rect) {
        return new Block(id, type, text, text, page, rect, 600, 840, .99, quality, indexed, -1, -1);
    }
}
