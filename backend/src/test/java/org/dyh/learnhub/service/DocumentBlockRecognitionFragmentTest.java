package org.dyh.learnhub.service;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DocumentBlockRecognitionFragmentTest {
    private static final byte[] CROP = {1};
    private static final double[] EQUATION = {120, 300, 660, 420};
    private static final double[] RIGHT_NUMBER = {800, 340, 910, 380};

    private final DocumentDeepSeekOcrClient deepSeek = mock(DocumentDeepSeekOcrClient.class);
    private final DocumentVisionClient vision = mock(DocumentVisionClient.class);
    private final DocumentBlockRecognition recognition = new DocumentBlockRecognition(mock(DocumentOcrClient.class), deepSeek, vision);

    @Test void deepSeekMergesAStandaloneNumberFromTheRightOfTheFormula() {
        deepSeekOutput("""
                <|ref|>equation<|/ref|><|det|>[[120,300,660,420]]<|/det|>
                $$x^2+1$$
                <|ref|>text<|/ref|><|det|>[[800,340,910,380]]<|/det|>
                （15−6）
                """);
        assertEquals(new DocumentBlockRecognition.Preview("x^2+1\n\\tag{15-6}", "formula", "deepseek_ocr"),
                recognition.recognize(CROP, pending("formula"), "deepseek_ocr"));
    }

    @Test void visionMergesANumberEvenIfItIsReportedAsAFormulaOrListedFirst() {
        for (String number : List.of("(15-6)", "\\left(15-6\\right)", "\\tag{15-6}")) {
            visionOutput(formula(number, RIGHT_NUMBER), formula("x^2+1", EQUATION));
            assertEquals(new DocumentBlockRecognition.Preview("x^2+1\n\\tag{15-6}", "formula", "vision"),
                    recognition.recognize(CROP, pending("formula"), "vision"));
        }
    }

    @Test void visionLeavesAnExistingMatchingTagInPlaceAndRejectsConflictingOrDuplicateTags() {
        var number = text("para", "(15-6)", RIGHT_NUMBER);
        visionOutput(formula("x^2+1 \\tag{15-6}", EQUATION), number);
        assertEquals("x^2+1 \\tag{15-6}", recognition.recognize(CROP, pending("formula"), "vision").content());
        visionOutput(formula("x^2+1 \\tag*{(15-6)}", EQUATION), number);
        assertEquals("x^2+1 \\tag*{(15-6)}", recognition.recognize(CROP, pending("formula"), "vision").content());

        visionOutput(formula("x^2+1 \\tag{15-7}", EQUATION), number);
        assertAmbiguous();
        visionOutput(formula("x^2+1 \\tag{15-6} \\tag{15-6}", EQUATION), number);
        assertAmbiguous();
    }

    @Test void visionRequiresAnUnambiguousNumberToTheRightOnTheSameLine() {
        var main = formula("x^2+1", EQUATION);
        visionOutput(main, text("para", "(15-6)", new double[]{40, 340, 115, 380}));
        assertAmbiguous();
        visionOutput(main, text("para", "(15-6)", new double[]{800, 500, 910, 540}));
        assertAmbiguous();
        visionOutput(main, text("para", "(15-6)", null));
        assertAmbiguous();
        visionOutput(main, text("heading", "(15-6)", RIGHT_NUMBER));
        assertAmbiguous();
        visionOutput(main, text("para", "See (15-6)", RIGHT_NUMBER));
        assertAmbiguous();
    }

    @Test void visionDoesNotJoinDistinctFormulasOrMergeNumbersIntoAnotherBlockType() {
        var main = formula("x^2+1", EQUATION);
        var number = text("para", "(15-6)", RIGHT_NUMBER);
        visionOutput(main, formula("y-3", RIGHT_NUMBER));
        assertAmbiguous();
        visionOutput(main, formula("15-6", RIGHT_NUMBER));
        assertAmbiguous();
        visionOutput(main, number, text("para", "(15-7)", RIGHT_NUMBER));
        assertAmbiguous();
        visionOutput(main, number);
        assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,
                () -> recognition.recognize(CROP, pending("para"), "vision"));
    }

    @Test void deepSeekDoesNotGuessNumberOwnershipFromOutputOrderWithoutABox() {
        deepSeekOutput("""
                (15-6)
                <|ref|>equation<|/ref|><|det|>[[120,300,660,420]]<|/det|>
                x^2+1
                """);
        assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,
                () -> recognition.recognize(CROP, pending("formula"), "deepseek_ocr"));
    }

    @Test void interactiveVisionKeepsEachFormulaAndLiteralProseInTheFirstResponseOrder() {
        String label = "参数甲 [注记] *原文*";
        formulaCropOutput(text("para", label, null), formula("x^2+1", EQUATION), text("para", "参数乙", null),
                formula("y=2", RIGHT_NUMBER));

        assertEquals(new DocumentBlockRecognition.Preview(DocumentMarkdownWriter.literalText(label)
                        + "\n\n$$\nx^2+1\n$$\n\n参数乙\n\n$$\ny=2\n$$", "markdown", "vision"),
                recognition.recognizeSingleCrop(CROP, pending("formula"), "vision"));
        verify(vision).recognizeFormulaCrop(eq(CROP), any(Duration.class));
        verifyNoMoreInteractions(vision);
    }

    @Test void interactiveVisionStillMergesAnUnambiguousNumberWithOneRead() {
        formulaCropOutput(formula("x^2+1", EQUATION), text("para", "(15-6)", RIGHT_NUMBER));

        assertEquals(new DocumentBlockRecognition.Preview("x^2+1\n\\tag{15-6}", "formula", "vision"),
                recognition.recognizeSingleCrop(CROP, pending("formula"), "vision"));
        verify(vision).recognizeFormulaCrop(eq(CROP), any(Duration.class));
        verifyNoMoreInteractions(vision);
    }

    @Test void interactiveDeepSeekKeepsAFormulaAndAdjacentProse() {
        deepSeekOutput("""
                <|ref|>equation<|/ref|><|det|>[[120,300,660,420]]<|/det|>
                $$x^2+1$$
                <|ref|>text<|/ref|><|det|>[[90,430,660,499]]<|/det|>
                公式下方说明
                """);

        assertEquals(new DocumentBlockRecognition.Preview("$$\nx^2+1\n$$\n\n公式下方说明", "markdown", "deepseek_ocr"),
                recognition.recognizeSingleCrop(CROP, pending("formula"), "deepseek_ocr"));
        verify(deepSeek).recognize(any(Path.class), eq("png"), any(Duration.class));
        verifyNoMoreInteractions(deepSeek);
    }

    @Test void interactiveVisionPreservesInlineMathFromAProviderMarkdownBlock() {
        String mixed = "若 $x > 0$ 则继续。";
        formulaCropOutput(text("markdown", mixed, EQUATION));

        assertEquals(new DocumentBlockRecognition.Preview(mixed, "markdown", "vision"),
                recognition.recognizeSingleCrop(CROP, pending("formula"), "vision"));
        verify(vision).recognizeFormulaCrop(eq(CROP), any(Duration.class));
        verifyNoMoreInteractions(vision);
    }

    @Test void interactiveVisionReturnsAnActionableMessageForUnsupportedStructuresWithOneRead() {
        formulaCropOutput(formula("x^2+1", EQUATION), text("code", "int count = 0;", RIGHT_NUMBER));

        var ambiguous = assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,
                () -> recognition.recognizeSingleCrop(CROP, pending("formula"), "vision"));
        assertTrue(ambiguous.getMessage().contains("请调整裁图范围或对照原图修改"));
        verify(vision).recognizeFormulaCrop(eq(CROP), any(Duration.class));
        verifyNoMoreInteractions(vision);
    }

    private void deepSeekOutput(String markup) {
        when(deepSeek.recognize(any(Path.class), eq("png"), any(Duration.class))).thenReturn(
                new DocumentDeepSeekOcrClient.Result(List.of(new DocumentDeepSeekOcrClient.Page(0, markup, "stop"))));
    }

    private void visionOutput(DocumentStructureClient.Block... blocks) {
        when(vision.recognizePage(eq(CROP), any(Duration.class))).thenReturn(
                new DocumentStructureClient.Result(1000, 1000, List.of(blocks), List.of()));
        formulaCropOutput(blocks);
    }

    private void formulaCropOutput(DocumentStructureClient.Block... blocks) {
        when(vision.recognizeFormulaCrop(eq(CROP), any(Duration.class))).thenReturn(
                new DocumentStructureClient.Result(1000, 1000, List.of(blocks), List.of()));
    }

    private void assertAmbiguous() {
        assertThrows(DocumentBlockRecognition.AmbiguousCrop.class,
                () -> recognition.recognize(CROP, pending("formula"), "vision"));
    }

    private static DocumentStructureClient.Block formula(String latex, double[] box) {
        return new DocumentStructureClient.Block("formula", "", box, null, 0, List.of(), latex);
    }

    private static DocumentStructureClient.Block text(String type, String content, double[] box) {
        return new DocumentStructureClient.Block(type, content, box, null, 0, List.of(), "");
    }

    private static DocumentIngestionService.Block pending(String type) {
        return new DocumentIngestionService.Block("synthetic", type, "", "", 1, EQUATION, 1000, 1000, null,
                "uncertain_formula", false, -1, -1, 0, null, "x^2+2", "needs_review", null);
    }
}
