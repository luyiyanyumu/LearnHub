package org.dyh.learnhub.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FormulaQualityChecksTest {
    private static final String SIGNED = """
            \\begin{array}{r@{\\quad}cccc}
            & \\text{符号位} & & & \\\\[-2pt]
            & \\downarrow & & & \\\\
            -3 \\longrightarrow & 1 & 1 & 0 & 1 \\\\
            -2 \\longrightarrow & 1 & 1 & 1 & 0 \\\\
            \\hline \\chi & 1 & 0 & 1 & 1
            \\end{array}
            """;

    @Test void rejectsMissingBitsColumnsAndIncorrectResultsWithoutGuessingDigits() {
        assertEquals("", FormulaQualityChecks.problem(SIGNED));
        assertEquals("", FormulaQualityChecks.problem(SIGNED.replace("r@{\\quad}cccc", "r:c:ccc")));
        assertTrue(FormulaQualityChecks.problem(SIGNED.replace("cccc", "ccc")).contains("5 格"));
        assertTrue(FormulaQualityChecks.problem(SIGNED.replace("1 & 1 & 0 & 1", "1 & 0 & 1")).contains("位数"));
        assertTrue(FormulaQualityChecks.problem(SIGNED.replace("-3", "-9")).contains("位数不足"));
        assertTrue(FormulaQualityChecks.problem(SIGNED.replace("-2", "-4")).contains("编码不符"));
        assertTrue(FormulaQualityChecks.problem(SIGNED.replace("1 & 0 & 1 & 1", "1 & 0 & 1 & 0")).contains("进位"));
    }

    @Test void avoidsAssumingAnEncodingOrAnArithmeticOperationWithoutEvidence() {
        String representations = "\\begin{array}{lc}\\text{符号位} & \\\\ -3\\to&1011 \\\\ -2\\to&1101\\end{array}";
        assertEquals("", FormulaQualityChecks.problem(representations));
        assertTrue(FormulaQualityChecks.problem(representations.replace("符号位", "补码")).contains("编码不符"));
        String ordinary = "\\begin{array}{r} 10 \\\\ +11 \\\\ \\hline 101 \\end{array}";
        assertEquals("", FormulaQualityChecks.problem(ordinary.replace("101", "21")));
        String unsigned = ordinary.replace(" 10 ", "\\text{二进制} \\\\ 10 ");
        assertEquals("", FormulaQualityChecks.problem(unsigned));
        assertTrue(FormulaQualityChecks.problem(unsigned.replace("101", "110")).contains("进位"));
        assertEquals("", FormulaQualityChecks.problem("\\begin{array}{r@{}l} a & b \\\\ x \\end{array}"));
    }

    @Test void distinguishesNestedCellsEscapedSeparatorsAndRaggedMatrices() {
        String matrix = "\\begin{pmatrix}1&2\\\\3&4\\end{pmatrix}";
        assertEquals("", FormulaQualityChecks.problem(matrix));
        assertEquals("", FormulaQualityChecks.problem("\\begin{array}{lc}\\text{A\\&B} & " + matrix + "\\end{array}"));
        assertEquals("", FormulaQualityChecks.problem("\\begin{bmatrix}a&\\substack{x\\\\y}\\\\b&c\\end{bmatrix}"));
        assertTrue(FormulaQualityChecks.problem(matrix.replace("3&4", "3")).contains("矩阵第 2 行"));
        assertTrue(FormulaQualityChecks.problem("\\begin{array}{c} a & " + matrix + "\\end{array}").contains("2 格"));
    }

    @Test void flagsIncompleteOrUnsafeFormulaInputAndKeepsValidShortForms() {
        for (String invalid : new String[]{null, "", "p_", "x^{a", "\\frac{a}", "\\sqrt{}", "\\text{?}",
                "\\begin{matrix}a", "\\href{javascript:bad}{x}", "x".repeat(12001)}) {
            assertFalse(FormulaQualityChecks.problem(invalid).isEmpty(), invalid);
        }
        for (String valid : new String[]{"p_0^2", "y=\\frac12", "\\frac{1}{\\sqrt{x}}", "P\\overline{Q}",
                "\\left(0,1\\right]", "\\text{A\\_B}", "\\begin{cases}1&x>0\\\\0&x\\le0\\end{cases}"}) {
            assertEquals("", FormulaQualityChecks.problem(valid), valid);
        }
    }

    @Test void requestsVisualComparisonForLayoutSensitiveStructures() {
        assertFalse(FormulaQualityChecks.requiresVisualCheck("x+y=3"));
        for (String latex : new String[]{SIGNED, "b_2", "a^{3}", "x'", "\\sqrt{3}", "\\frac12", "P\\overline{Q}",
                "\\begin{matrix}1\\end{matrix}", "x=y\\tag{7}", "a=b\\\\c=d", "y=3\nx=2"}) {
            assertTrue(FormulaQualityChecks.requiresVisualCheck(latex), latex);
        }
    }
}
