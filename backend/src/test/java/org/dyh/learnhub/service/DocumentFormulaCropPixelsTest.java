package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentFormulaCropPixelsTest {
    @Test void whitePdfBackgroundAndBorderInkDistinguishTheCompleteCrop() throws Exception {
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(120, 100));
            document.addPage(page);
            try (var canvas = new PDPageContentStream(document, page)) {
                canvas.setNonStrokingColor(Color.BLACK);
                canvas.addRect(30, 46, 65, 8);
                canvas.fill();
            }
            var complete = DocumentMediaAssets.pdfPng(document, 1, new double[]{25, 42, 100, 58});
            var image = ImageIO.read(new ByteArrayInputStream(complete));
            assertEquals(Color.WHITE.getRGB(), image.getRGB(0, 0));
            assertFalse(DocumentMediaAssets.formulaTouchesCropBoundary(complete));
            var tooNarrow = DocumentMediaAssets.pdfPng(document, 1, new double[]{35, 42, 80, 58});
            assertTrue(DocumentMediaAssets.formulaTouchesCropBoundary(tooNarrow));
        }
    }
}
