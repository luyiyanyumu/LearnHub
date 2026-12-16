package org.dyh.learnhub.service;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FormulaPreviewRendererTest {
    private static final String ARRAY = """
            \\begin{array}{r@{\\quad}ccc}
            & \\text{符号位} & & \\\\[-2pt]
            & \\downarrow & & \\\\
            -2 \\longrightarrow & 1 & 1 & 0 \\\\
            -1 \\longrightarrow & 1 & 1 & 1 \\\\[-2pt]
            \\hline \\chi & 1 & 0 & 1
            \\end{array}
            """;

    @Test void preservesChineseLabelsAndArrayRulesWithoutPrintingSpacingInstructions() throws IOException {
        if (new Font(Font.SERIF, Font.PLAIN, 30).canDisplayUpTo("符号位") != -1) {
            assertThrows(IllegalArgumentException.class, () -> render(ARRAY));
            return;
        }
        BufferedImage image = render(ARRAY);
        assertTrue(image.getHeight() > 140);
        assertTrue(longestStroke(image, 0, image.getWidth()) > image.getWidth() / 2);
        assertArrayEquals(bytes(ARRAY.replace("[-2pt]", "")), bytes(ARRAY));
        assertFalse(Arrays.equals(bytes(ARRAY), bytes(ARRAY.replace("符号位", "数值位"))));
        assertTrue(image.getWidth() > render(ARRAY.replace("@{\\quad}", "@{}")).getWidth());
    }

    @Test void placesHorizontalRuleBetweenOperandAndResultAndOverlineOnCorrectVariable() throws IOException {
        String array = "\\begin{array}{rr}\\times & 2\\\\[-2pt]\\hline & 1.25\\end{array}";
        BufferedImage ruled = render(array);
        assertTrue(longestStroke(ruled, 0, ruled.getWidth()) > ruled.getWidth() / 2);
        assertTrue(longestStroke(render(array.replace("\\hline", "")), 0, ruled.getWidth()) < 30);
        BufferedImage left = render("\\overline{P}Q");
        BufferedImage right = render("P\\overline{Q}");
        int mid = left.getWidth() / 2;
        assertTrue(longestStroke(left, 0, mid) > longestStroke(right, 0, mid));
        assertTrue(longestStroke(right, mid, right.getWidth()) > longestStroke(left, mid, left.getWidth()));
    }

    @Test void retainsTagAndStacksFormulasInANonblankPng() throws IOException {
        String formula = "\\frac{\\sqrt{x_1}}{y^2}";
        BufferedImage single = render(formula);
        assertTrue(render(formula + "\\tag{3-2}").getWidth() > single.getWidth() + 50);
        assertArrayEquals(bytes(formula + "\\tag{A}"), bytes(formula + "\\tag*{(A)}"));
        BufferedImage multiple = render(formula, "\\begin{aligned}a&=b\\\\c&=d\\end{aligned}");
        assertTrue(multiple.getHeight() > single.getHeight() + 40);
        assertTrue(longestStroke(multiple, 0, multiple.getWidth()) > 15);
        assertNotNull(render("x*{y}+\\alpha", "\\begin{pmatrix}a&b\\\\c&d\\end{pmatrix}"));
    }

    @Test void refusesUnsupportedCommandsExpansionAndEmptyOrExcessiveImages() {
        for (String latex : List.of("\\includegraphics{x}", "\\def\\x{a}", "\\newcommand{\\foo}{y}",
                "\\jlmDynamic{x}", "\\rule{999999em}{1pt}", "\\begin{array}{*{20000}{c}}1\\end{array}",
                "\\begin{array}{r@{A}l}a&b\\end{array}", "a%hidden", "x\\", "{}", "\\quad",
                "{".repeat(33) + "x" + "}".repeat(33), "\\quad".repeat(501),
                "\\begin{matrix}".repeat(9) + "1" + "\\end{matrix}".repeat(9),
                "\\begin{array}{c}" + "1\\\\".repeat(99) + "2\\end{array}",
                "x+".repeat(200) + "y", "7".repeat(4097))) {
            var error = assertThrows(IllegalArgumentException.class, () -> bytes(latex), latex);
            assertEquals("公式无法安全生成核对图，请对照原图人工核对", error.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> bytes());
        assertThrows(IllegalArgumentException.class, () -> bytes("x=1", "{}"));
        assertThrows(IllegalArgumentException.class, () -> FormulaPreviewRenderer.render(Collections.nCopies(13, "x")));
    }

    private static byte[] bytes(String... latex) {
        return FormulaPreviewRenderer.render(List.of(latex));
    }

    private static BufferedImage render(String... latex) throws IOException {
        byte[] png = bytes(latex);
        assertArrayEquals(new byte[]{-119, 80, 78, 71, 13, 10, 26, 10}, Arrays.copyOf(png, 8));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(image);
        assertTrue(longestStroke(image, 0, image.getWidth()) > 0);
        return image;
    }

    private static int longestStroke(BufferedImage image, int start, int end) {
        int longest = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            int run = 0;
            for (int x = start; x < Math.min(end, image.getWidth()); x++) {
                run = (image.getRGB(x, y) & 0xff) < 165 ? run + 1 : 0;
                longest = Math.max(run, longest);
            }
        }
        return longest;
    }
}
