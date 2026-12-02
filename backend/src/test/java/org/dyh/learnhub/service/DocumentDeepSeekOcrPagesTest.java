package org.dyh.learnhub.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DocumentDeepSeekOcrPagesTest {
    @Test
    void mapsOfficialLayoutBoxesAndPreservesDocumentStructure() {
        String raw = "<｜grounding｜>\n" + marked("title", "[[50, 25, 950, 75]]", "# 合成教材")
                + marked("text", "[[50, 100, 940, 200]]",
                "正文 **加粗**和行内公式 $x^2$[^1] 与 $a < b > c$\n\n1. 主项\n   - 子项\n\n[^1]: 合成脚注")
                + marked("table", "[[50, 210, 950, 400]]",
                "<table><tr><th colspan=\"2\">指标</th></tr><tr><td>A</td><td>7</td></tr></table>")
                + marked("algorithm", "[[50, 415, 950, 580]]", FENCE + "jsp\n    <%= \"A\" %>\n" + FENCE)
                + marked("equation", "[[100, 600, 900, 650]]", "$$\nx^2 + y^2\n$$")
                + marked("image", "[[200, 700, 800, 900]]", "<｜end▁of▁sentence｜>");

        var result = DocumentDeepSeekOcrPages.parse(2, 600, 800, "pt", raw, false);
        var page = result.page();
        assertFalse(result.layoutWarning());
        assertEquals("deepseek_ocr", page.method());
        assertEquals("pt", page.coordinateUnit());
        assertEquals(List.of("heading", "markdown", "table", "code", "formula", "figure"),
                page.blocks().stream().map(DocumentIngestionService.Block::type).toList());
        assertEquals("p2-b1", page.blocks().getFirst().id());
        assertArrayEquals(new double[] {30, 20, 570, 60}, page.blocks().getFirst().rect(), 0.0001);
        assertArrayEquals(new double[] {120, 560, 480, 720}, page.blocks().getLast().rect(), 0.0001);

        var rendered = DocumentMarkdownWriter.render(extraction(page));
        assertTrue(rendered.markdown().contains("id=\"source-page-2\""));
        assertTrue(rendered.markdown().contains("# 合成教材"));
        assertTrue(rendered.markdown().contains("行内公式 $x^2$[^1]"));
        assertTrue(rendered.markdown().contains("$a < b > c$"));
        assertTrue(rendered.markdown().contains("1. 主项\n   - 子项\n\n[^1]: 合成脚注"));
        assertTrue(rendered.markdown().contains("<th colspan=\"2\">指标</th>"));
        assertTrue(rendered.markdown().contains(FENCE + "jsp\n    <%= \"A\" %>\n" + FENCE));
        assertFalse(rendered.markdown().contains("｜ref｜"));
        assertFalse(rendered.markdown().contains("end▁of▁sentence"));
        var equation = page.blocks().get(4);
        assertEquals("needs_review", equation.latexStatus());
        assertEquals("x^2 + y^2", equation.latex());
        assertFalse(equation.indexed());
        assertNull(page.blocks().getLast().src());
    }

    @Test
    void preservesCodeMistakenForAnEquationWithItsOriginalBox() {
        String jsp = "<%= sample() %><br />";
        String raw = marked("equation", "[[10, 30, 900, 120]]", "$$\n" + jsp + "\n$$")
                + marked("equation", "[[20, 180, 800, 240]]", "$$\nf(x)=x^2\n$$");
        var result = DocumentDeepSeekOcrPages.parse(1, 600, 800, "pt", raw, false);
        var code = result.page().blocks().getFirst();
        var formula = result.page().blocks().getLast();
        assertEquals("code", code.type());
        assertEquals(jsp, code.cleanText());
        assertEquals(FENCE + "jsp\n" + jsp + "\n" + FENCE, code.markdown());
        assertArrayEquals(new double[]{6, 24, 540, 96}, code.rect(), 0.0001);
        assertTrue(code.indexed());
        assertNull(code.latexStatus());
        assertEquals("formula", formula.type());
        assertEquals("f(x)=x^2", formula.latex());
        assertEquals("needs_review", formula.latexStatus());
        assertFalse(formula.indexed());
        assertFalse(DocumentDeepSeekOcrPages.parse(1, 600, 800, "pt", raw, true)
                .page().blocks().getFirst().indexed(), "Truncated page code stays outside the retrieval projection");
    }

    @Test
    void rejectsInvalidCoordinatesAndDoesNotTrustImagesOrDocumentAnchorsFromTheService() {
        String raw = marked("image", "[[20, 40, 1010, 200]]", "![插图](https://example.test/original.png)")
                + marked("text", "[[20, 60, 40, 60]]", "<a id=\"source-page-47\">可见内容</a>\n\n"
                        + "<img src=\"assets/" + "a".repeat(64) + ".png\">\n\n"
                        + "<table onclick=\"run()\"><tr><td rowspan=\"2\">数据</td></tr></table>\n\n"
                        + "![可见标题][remote]\n\n[remote]: https://example.test/another.png");
        var result = DocumentDeepSeekOcrPages.parse(1, 700, 900, "pt", raw, false);
        assertTrue(result.layoutWarning());
        assertNull(result.page().blocks().getFirst().rect());
        assertNull(result.page().blocks().getLast().rect());

        String rendered = DocumentMarkdownWriter.render(extraction(result.page())).markdown();
        assertTrue(rendered.contains("可见内容"));
        assertTrue(rendered.contains("<td rowspan=\"2\">数据</td>"));
        assertTrue(rendered.contains("可见标题"));
        assertFalse(rendered.contains("id=\"source-page-47\""));
        assertFalse(rendered.contains("<img"));
        assertFalse(rendered.contains("![插图]"));
        assertFalse(rendered.contains("![可见标题]"));
        assertFalse(rendered.contains("onclick"));
    }

    @Test
    void sanitizesTableHtmlAndLinkTargetsForStandaloneMarkdownExport() {
        String raw = marked("table", "[[20, 40, 900, 200]]", """
                <table class="unsupported">
                  <tr>
                    <td colspan="2" onmouseover="synthetic()">数据</td>
                    <script>合成文本</script>
                    <td>&#33;[图](https://example.test/model.png)</td>
                  </tr>
                </table>
                """) + marked("text", "[[20, 220, 900, 400]]", """
                [危险说明](javascript:synthetic) [保留来源](https://example.test/source) [页内](#title)

                [保留引用][unsafe-ref]

                [unsafe-ref]: file:///synthetic.pdf

                <https://example.test/autolink>
                """) + marked("code", "[[20, 450, 900, 600]]",
                FENCE + "html\n<td onmouseover=\"literal-data\"><script>SSR 教材示例</script></td>\n" + FENCE);
        var result = DocumentDeepSeekOcrPages.parse(1, 700, 900, "pt", raw, false);
        var blocks = result.page().blocks();
        assertFalse(result.layoutWarning());
        assertEquals("table", blocks.getFirst().type());
        String table = blocks.getFirst().markdown();
        assertTrue(table.contains("<td colspan=\"2\">数据</td>"));
        assertFalse(table.contains("class="));
        assertFalse(table.contains("onmouseover"));
        assertFalse(table.contains("<script"));
        assertFalse(table.contains("&#33;["));

        String body = blocks.get(1).markdown();
        assertTrue(body.contains("危险说明"));
        assertTrue(body.contains("保留引用"));
        assertTrue(body.contains("[保留来源](https://example.test/source)"));
        assertTrue(body.contains("[页内](#title)"));
        assertTrue(body.contains("<https://example.test/autolink>"));
        assertFalse(body.contains("javascript:"));
        assertFalse(body.contains("file:///"));
        assertTrue(blocks.getLast().markdown().contains("<td onmouseover=\"literal-data\"><script>SSR 教材示例</script></td>"));
    }

    @Test
    void handlesLiteralReferenceTextAndMultipleFiguresInNormalizedCoordinates() {
        String raw = marked("标题", "[[70, 80, 200, 140]]", "")
                + "<|ref|>image<|/ref|><|det|>[[10, 100, 100, 200], [120, 100, 220, 200]]<|/det|>\n";
        var result = DocumentDeepSeekOcrPages.parse(1, 1000, 1000, "normalized", raw, false);

        assertFalse(result.layoutWarning());
        assertEquals(3, result.page().blocks().size());
        assertEquals("标题", result.page().blocks().getFirst().cleanText());
        assertArrayEquals(new double[] {10, 100, 100, 200}, result.page().blocks().get(1).rect(), 0.0001);
        assertArrayEquals(new double[] {120, 100, 220, 200}, result.page().blocks().get(2).rect(), 0.0001);
        assertFalse(DocumentMarkdownWriter.render(extraction(result.page())).markdown().contains("source-page"));
    }

    @Test
    void truncatedPageRetainsReadableCodeWithoutIndexingOrConsumingTheNextPage() {
        String literal = "<｜ref｜>image<｜/ref｜><｜box｜>[[1, 2, 3, 4]]<｜/box｜>";
        String raw = marked("code", "[[10, 10, 900, 100]]", FENCE + "html\n<a id=\"literal-code\">" + literal);
        var result = DocumentDeepSeekOcrPages.parse(1, 600, 800, "pt", raw, true);
        var blocks = result.page().blocks();
        assertTrue(result.layoutWarning());
        assertEquals(1, blocks.size());
        assertFalse(blocks.getFirst().indexed());
        assertEquals("deepseek_ocr_truncated", blocks.getFirst().quality());
        assertEquals(FENCE + "html\n<a id=\"literal-code\">" + literal + "\n" + FENCE, blocks.getFirst().markdown());
    }

    @Test
    void acceptsCodeFencesImmediatelyAfterProviderMetadata() {
        String source = "<｜ref｜>code<｜/ref｜><｜box｜>[[10, 10, 900, 100]]<｜/box｜>"
                + FENCE + "java\nint a = 0;\n" + FENCE + "\n\n"
                + marked("text", "[[10, 110, 900, 200]]", "合成正文");
        var result = DocumentDeepSeekOcrPages.parse(1, 600, 800, "pt", source, false);
        assertFalse(result.layoutWarning());
        assertEquals(List.of("code", "markdown"), result.page().blocks().stream().map(DocumentIngestionService.Block::type).toList());
        assertEquals(FENCE + "java\nint a = 0;\n" + FENCE, result.page().blocks().getFirst().markdown());
        assertEquals("合成正文", result.page().blocks().getLast().cleanText());
    }

    @Test
    void plainTextFallbackKeepsPageReadableWithoutMakingUpCoordinates() {
        var plain = DocumentDeepSeekOcrPages.parse(5, 600, 800, "pt", "可见的合成正文", false);
        var blank = DocumentDeepSeekOcrPages.parse(6, 600, 800, "pt", "\n", false);

        assertTrue(plain.layoutWarning());
        assertTrue(plain.page().blocks().getFirst().indexed());
        assertNull(plain.page().blocks().getFirst().rect());
        assertEquals("可见的合成正文", plain.page().blocks().getFirst().cleanText());
        assertTrue(blank.layoutWarning());
        assertTrue(blank.page().blocks().isEmpty());
        assertEquals("deepseek_ocr", blank.page().method());
    }

    private static final String FENCE = String.valueOf((char) 96).repeat(3);

    private static String marked(String label, String box, String content) {
        return "<｜ref｜>" + label + "<｜/ref｜><｜box｜>" + box + "<｜/box｜>\n" + content + "\n\n";
    }

    private static DocumentIngestionService.Extraction extraction(DocumentIngestionService.Page page) {
        return new DocumentIngestionService.Extraction("ok", "", 0, null, "a".repeat(64), "deepseek-ocr",
                List.of(page), new DocumentIngestionService.QualityReport(2, 1, 1, 0, null, List.of(), false, false));
    }
}
