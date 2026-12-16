package org.dyh.learnhub.service;

import lombok.RequiredArgsConstructor;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Prepares evidence for one chat turn without importing the original into the library. */
@Service
@RequiredArgsConstructor
public class AgentAttachmentService {
    static final int MAX_BYTES = 10 * 1024 * 1024;
    static final int MAX_CHARS = 12_000;
    private static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "jfif", "bmp", "gif", "webp", "tif", "tiff");
    private final DocumentTextService documents;
    private final DocumentVisionClient vision;
    private final DocumentOcrClient ocr;

    public record Prepared(String name, String kind, String text, boolean truncated, String method) {}

    public Prepared prepare(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("附件为空，请选择有内容的文件");
        if (file.getSize() > MAX_BYTES) throw new IllegalArgumentException("单个附件不能超过 10 MiB");
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (name.isEmpty()) name = "剪贴板附件";
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        name = prefix(name, 180);
        String mime = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        try {
            Path source = Files.createTempFile("learnhub-chat-", ".tmp");
            try {
                file.transferTo(source);
                if (IMAGES.contains(ext) || mime.startsWith("image/")) return image(source, name);
                if ("pdf".equals(ext) || mime.equals("application/pdf")) return pdf(source, name);
                if ("doc".equals(ext) || DocumentFormatAdapter.structured(ext)) return officeOrEpub(source, name, ext);
                return prepared(name, "file", plainText(Files.readAllBytes(source)), false, "document");
            } finally {
                Files.deleteIfExists(source);
            }
        } catch (InvalidPasswordException encrypted) {
            throw new IllegalArgumentException("PDF 受密码保护，请先解锁再发送");
        } catch (IOException invalid) {
            throw new IllegalArgumentException("附件无法读取，请检查文件格式、完整性及是否加密");
        }
    }

    private Prepared image(Path source, String name) {
        byte[] png;
        try {
            // The shared raster decoder validates dimensions before allocating and bounds the PNG output.
            png = DocumentMediaAssets.rasterPng(source, 0, null);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("图片无法解码或尺寸过大，请将图片缩小或转为 PNG、JPEG 后再发送");
        }
        var visual = vision.analyze(png, "figure", Duration.ofSeconds(45));
        if (Set.of("recognized", "partial").contains(visual.status())) {
            List<String> content = new ArrayList<>();
            if (!visual.ocrText().isBlank()) content.add(visual.ocrText());
            if (visual.questionText() != null && !visual.questionText().isBlank()
                    && !visual.ocrText().contains(visual.questionText())) content.add(visual.questionText());
            if (!visual.latex().isBlank()) content.add("$$\n" + visual.latex() + "\n$$");
            for (String formula : visual.formulas()) content.add("$$\n" + formula + "\n$$");
            if (!visual.description().isBlank()) content.add("图像描述：" + visual.description());
            if (!content.isEmpty()) {
                if (visual.uncertain()) content.add("部分细节未能确认。");
                return prepared(name, "image", String.join("\n\n", content), false, "vision");
            }
        }
        DocumentOcrClient.Result result;
        try {
            var local = ocr.localTarget();
            if (local == null) throw new IllegalStateException("未配置本地文字 OCR");
            result = ocr.recognize(local, png, Duration.ofSeconds(30));
        } catch (RuntimeException unavailable) {
            throw new IllegalArgumentException("图片未能识别，请在设置中检查支持图片的「资料多模态识别」模型或本地文字 OCR 服务");
        }
        String text = result.blocks().stream().map(DocumentOcrClient.Block::text)
                .filter(value -> !value.isBlank()).collect(Collectors.joining("\n"));
        if (text.isBlank()) throw new IllegalArgumentException(
                "本地 OCR 未读到文字。如需分析照片或图形，请设置支持图片的「资料多模态识别」模型");
        return prepared(name, "image", text, false, "ocr");
    }

    private Prepared officeOrEpub(Path source, String name, String ext) throws IOException {
        DocumentMediaAssets.validateOffice(source);
        if (DocumentFormatAdapter.structured(ext)) {
            DocumentIngestionService.Extraction extracted;
            try {
                extracted = DocumentFormatAdapter.extract(source, ext);
            } catch (RuntimeException invalidPackage) {
                // POI reports some malformed or encrypted containers through unchecked exceptions.
                throw new IOException("无法读取文档", invalidPackage);
            }
            return prepared(name, "file", extracted.text(), extracted.report().truncated(), "document");
        }
        var doc = documents.extract(source, ext, Files.size(source));
        if (DocumentTextService.STATUS_FAILED.equals(doc.status())) throw new IOException("无法读取 Word 文档");
        return prepared(name, "file", doc.text(), false, "document");
    }

    private static Prepared pdf(Path source, String name) throws IOException {
        try (var document = Loader.loadPDF(source.toFile())) {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setEndPage(DocumentTextService.MAX_PDF_PAGES);
            // Stop visiting pages as soon as enough text is available for this turn.
            var output = new LimitedPdfText();
            boolean truncated = document.getNumberOfPages() > DocumentTextService.MAX_PDF_PAGES;
            try {
                stripper.writeText(document, output);
            } catch (TextLimit reached) {
                truncated = true;
            }
            String text = DocumentTextService.tidy(output.text.toString());
            if (text.isBlank()) throw new IllegalArgumentException("PDF 未读到文字；扫描件可将所需页面截图粘贴到对话");
            return prepared(name, "file", text, truncated, "document");
        }
    }

    private static final class TextLimit extends IOException {}

    private static final class LimitedPdfText extends Writer {
        final StringBuilder text = new StringBuilder();
        @Override public void write(char[] chars, int start, int count) throws IOException {
            int available = MAX_CHARS + 1 - text.length();
            text.append(chars, start, Math.min(available, count));
            if (count > available) throw new TextLimit();
        }
        @Override public void flush() {}
        @Override public void close() {}
    }

    private static String plainText(byte[] bytes) {
        boolean utf16Bom = bytes.length >= 2 && ((bytes[0] == -1 && bytes[1] == -2) || (bytes[0] == -2 && bytes[1] == -1));
        var encodings = utf16Bom ? List.of(StandardCharsets.UTF_16)
                : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"));
        for (Charset charset : encodings) {
            try {
                var text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                if (text.chars().anyMatch(c -> Character.isISOControl(c) && "\n\t\r\f".indexOf(c) < 0)) break;
                return text.startsWith("\uFEFF") ? text.substring(1) : text;
            } catch (CharacterCodingException invalidEncoding) {
                // A legacy Chinese text file can be valid GB18030 even when UTF-8 fails.
            }
        }
        throw new IllegalArgumentException("附件不是可读取的文本；支持图片、PDF、Office、EPUB、文本和代码文件");
    }

    private static Prepared prepared(String name, String kind, String text, boolean truncated, String method) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("附件没有可读取的正文");
        String value = prefix(text, MAX_CHARS);
        if (value.isBlank()) value = prefix(text.stripLeading(), MAX_CHARS);
        return new Prepared(name, kind, value, truncated || value.length() < text.length(), method);
    }

    private static String prefix(String text, int max) {
        if (text.length() <= max) return text;
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
