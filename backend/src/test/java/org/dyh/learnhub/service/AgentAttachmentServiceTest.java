package org.dyh.learnhub.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentAttachmentServiceTest {
    private final DocumentVisionClient vision = mock(DocumentVisionClient.class);
    private final DocumentOcrClient ocr = mock(DocumentOcrClient.class);
    private final AgentAttachmentService service = new AgentAttachmentService(new DocumentTextService(), vision, ocr);

    @Test void readsPlainCodeIncludingLeadingIndentAndBoundsThePrompt() {
        var parsed = service.prepare(file("C:\\synthetic\\example.py", "  return 1\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals("example.py", parsed.name());
        assertEquals("  return 1\n", parsed.text());
        assertEquals("file", parsed.kind());
        assertFalse(parsed.truncated());
        String large = "a".repeat(AgentAttachmentService.MAX_CHARS - 1) + "🙂b";
        var clipped = service.prepare(file("test.txt", large.getBytes(StandardCharsets.UTF_16)));
        assertEquals(AgentAttachmentService.MAX_CHARS - 1, clipped.text().length());
        assertTrue(clipped.truncated());
    }

    @Test void readsRealWordAndPdfWithoutCallingAnyModel() throws Exception {
        try (var word = new XWPFDocument(); var data = new ByteArrayOutputStream()) {
            word.createParagraph().createRun().setText("合成段落甲");
            word.write(data);
            assertTrue(service.prepare(file("test.docx", data.toByteArray())).text().contains("合成段落甲"));
        }
        try (var pdf = new PDDocument(); var data = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
                content.newLineAtOffset(40, 740);
                content.showText("Synthetic PDF attachment");
                content.endText();
            }
            pdf.save(data);
            assertTrue(service.prepare(file("test.pdf", data.toByteArray())).text().contains("Synthetic PDF attachment"));
        }
        verifyNoInteractions(vision, ocr);
    }

    @Test void alsoReadsLegacyNonZipWorkbooksAndRejectsInvalidOfficePackages() throws Exception {
        try (var workbook = new HSSFWorkbook(); var data = new ByteArrayOutputStream()) {
            workbook.createSheet("Synthetic").createRow(0).createCell(0).setCellValue("旧版表格样本");
            workbook.write(data);
            assertTrue(service.prepare(file("legacy.xls", data.toByteArray())).text().contains("旧版表格样本"));
        }
        for (String name : List.of("wrong.doc", "wrong.xlsx", "wrong.pptx", "wrong.epub")) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.prepare(file(name, "invalid synthetic file".getBytes(StandardCharsets.UTF_8))));
        }
    }

    @Test void imagePixelsGoToVisionAndTheAnswerCarriesDescriptionEvenWithoutText() throws Exception {
        when(vision.analyze(any(), eq("figure"), any())).thenAnswer(call -> {
            DocumentVisionClient.validatePng(call.getArgument(0));
            return visionResult("recognized", "两个绿色方块");
        });
        var result = service.prepare(file("diagram.jpg", imageBytes()));
        assertEquals("image", result.kind());
        assertEquals("vision", result.method());
        assertTrue(result.text().contains("两个绿色方块"));
        verifyNoInteractions(ocr);
    }

    @Test void failedVisionUsesLocalOcrAndReportsAnUnreadableImage() throws Exception {
        when(vision.analyze(any(), eq("figure"), any())).thenReturn(visionResult("unavailable", ""));
        var local = new OcrModelRouting.Endpoint(URI.create("http://localhost/"), "", "local");
        when(ocr.localTarget()).thenReturn(local);
        var output = new DocumentOcrClient.Result("local", "1", 2, 2, List.of(
                new DocumentOcrClient.Block("1", "para", "合成文字", new double[]{0, 0, 2, 2}, .99, 1)), List.of());
        when(ocr.recognize(eq(local), any(), any())).thenReturn(output,
                new DocumentOcrClient.Result("local", "1", 2, 2, List.of(), List.of()));
        byte[] pixels = imageBytes();
        var parsed = service.prepare(file("clipboard.jpg", pixels));
        assertEquals("ocr", parsed.method());
        assertEquals("合成文字", parsed.text());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.prepare(file("blank.jpg", pixels))).getMessage().contains("未读到文字"));
    }

    @Test void rejectsBinaryEmptyAndOversizeFilesAndCleansUpEvenAfterFailure() {
        assertThrows(IllegalArgumentException.class, () -> service.prepare(file("bad.exe", new byte[]{0, 1, 2})));
        assertThrows(IllegalArgumentException.class, () -> service.prepare(file("empty.txt", new byte[0])));
        assertThrows(IllegalArgumentException.class, () -> service.prepare(file("big.txt", new byte[AgentAttachmentService.MAX_BYTES + 1])));
        assertThrows(IllegalArgumentException.class, () -> service.prepare(file("invalid.png", "not a PNG".getBytes(StandardCharsets.UTF_8))));
        var documents = mock(DocumentTextService.class);
        var seen = new AtomicReference<Path>();
        when(documents.extract(any(), eq("doc"), anyLong())).thenAnswer(call -> {
            seen.set(call.getArgument(0));
            assertTrue(Files.isRegularFile(seen.get()));
            throw new IllegalArgumentException("synthetic failure");
        });
        var isolated = new AgentAttachmentService(documents, vision, ocr);
        assertThrows(IllegalArgumentException.class, () -> isolated.prepare(file("test.doc", new byte[]{1, 2, 3})));
        assertFalse(Files.exists(seen.get()));
    }

    private static MockMultipartFile file(String name, byte[] bytes) {
        return new MockMultipartFile("file", name, "application/octet-stream", bytes);
    }

    private static byte[] imageBytes() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return out.toByteArray();
    }

    private static DocumentVisionClient.Result visionResult(String status, String description) {
        return new DocumentVisionClient.Result("image", status, "", "", description, List.of(), false,
                List.of(), "synthetic", "synthetic", "v1");
    }
}
