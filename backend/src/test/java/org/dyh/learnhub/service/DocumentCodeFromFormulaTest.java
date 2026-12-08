package org.dyh.learnhub.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DocumentCodeFromFormulaTest {
    @Test
    void preservesOriginalCodeExactlyWhenSyntaxIsRecognizable() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-16\" standalone=\"no\"?>";
        assertSnippet(xml, "\\mathrm{corrupted}", xml, "xml");
        String element = "<setup mode=\"test\">\n  <entry id=\"generated\" />\n</setup>";
        assertSnippet(element, null, element, "xml");
        String jsp = "<%= y+1 %><br />\n<%= render() %>";
        assertSnippet(jsp, null, jsp, "jsp");
        String java = "if (session != null) {\n  session.close();\n  session = null;\n}";
        assertSnippet(java, null, java, "java");
    }

    @Test
    void removesOnlySupportedOcrMarkupFromStrongCodeForms() {
        assertSnippet("", "\\(\\mathrm{if}(stream != \\mathrm{null})\\quad\\{\\)",
                "if(stream != null) {", "java");
        assertSnippet(null, "\\texttt{fetcher = null;}", "fetcher = null;", "java");
        assertSnippet(null, "<\\%=\\text{render()}\\ \\%>", "<%=render() %>", "jsp");
        assertSnippet(null, "<?\\mathrm{xml}\\quad\\mathrm{version}=\"1.0\"?>", "<?xml version=\"1.0\"?>", "xml");
    }

    @Test
    void acceptsStrongLiteralPythonWithoutReconstructingLossyLatex() {
        String assignment = "  value = pattern.sub(r\"\\d+\", \" \", value).strip()";
        assertSnippet(assignment, "\\mathrm{corrupted}", assignment, "python");
        assertSnippet(null, "if low == high:", "if low == high:", "python");
        assertNull(DocumentCodeFromFormula.detect("if low = high:", null));
        assertNull(DocumentCodeFromFormula.detect("value = f(x)", null));
        assertNull(DocumentCodeFromFormula.detect(null, "\\texttt{if low == high:}"));
    }

    @Test
    void keepsMathAndAmbiguousOrDamagedTranscriptionReviewable() {
        for (String latex : List.of("x=1;", "f(x);", "f(x)=x+1", "\\cos x=0;", "<x>", "\\langle x \\rangle",
                "P(A\\mid B)=\\frac{1}{2}", "\\{x \\mid x>0\\}", "<?\\mathrm{x m l}\\quad\\mathrm{version}=1.0?",
                "<\\frac{x}{y}=x+1\\frac{x}{y}>", "\\mathrm{if}(\\mathrm{se}t!=\\mathrm{nu}II)\\{",
                "\\cos n=n u I I;", "\\textcircled{1}\\textcircled{1}"))
            assertNull(DocumentCodeFromFormula.detect(null, latex), latex);
        assertNull(DocumentCodeFromFormula.detect("y=1", "\\texttt{session = null;}"));
        assertNull(DocumentCodeFromFormula.detect("x=1;\nWe use this expression.", null));
        assertNull(DocumentCodeFromFormula.detect("System.out.print(\"\uFFFD\");", null));
        assertNull(DocumentCodeFromFormula.detect("System.out.print(\"\uE100\");", null));
        assertNull(DocumentCodeFromFormula.detect("System.out.print(\"\u001B\");", null));
    }

    private static void assertSnippet(String text, String latex, String code, String language) {
        assertEquals(new DocumentCodeFromFormula.Snippet(code, language), DocumentCodeFromFormula.detect(text, latex));
    }
}
