package org.dyh.learnhub.service;

import lombok.RequiredArgsConstructor;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.parser.Parser;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reuses the configured providers for a single original crop and prepares a manual-review preview. */
@Service
@RequiredArgsConstructor
public class DocumentBlockRecognition {
    private static final Duration TIMEOUT = Duration.ofSeconds(55);
    private static final Set<String> METHODS = Set.of("ocr", "deepseek_ocr", "vision");
    private static final Parser MARKDOWN = Parser.builder().build();
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("\\|?\\s*:?-+:?(?:\\s*\\|\\s*:?-+:?)*\\s*\\|?");
    private static final String EQUATION_NUMBER = "[0-9]{1,4}(?:\\h*[-.−–—－]\\h*[0-9]{1,4}){0,3}[A-Za-z]?";
    private static final Pattern NUMBER_FRAGMENT = Pattern.compile(
            "(?:\\(\\h*(" + EQUATION_NUMBER + ")\\h*\\)|（\\h*(" + EQUATION_NUMBER + ")\\h*）)");
    private static final Pattern SIZED_NUMBER_FRAGMENT = Pattern.compile(
            "\\\\left\\h*\\(\\h*(" + EQUATION_NUMBER + ")\\h*\\\\right\\h*\\)");
    private static final Pattern NUMBER_VALUE = Pattern.compile(EQUATION_NUMBER);
    private static final Pattern HORIZONTAL_SPACE = Pattern.compile("\\h+");
    private static final Pattern LATEX_TAG_COMMAND = Pattern.compile("(?<!\\\\)\\\\tag(?![A-Za-z])");
    private static final Pattern NUMBER_TAG = Pattern.compile("\\\\tag(\\*)?\\s*\\{([^{}]+)}");

    private final DocumentOcrClient ocr;
    private final DocumentDeepSeekOcrClient deepSeekOcr;
    private final DocumentVisionClient vision;

    public record Preview(String content, String contentType, String method) { }

    private record Piece(Preview preview, double[] rect, String number, String markdown) {
        private Piece(Preview preview, double[] rect, String number) {
            this(preview, rect, number, null);
        }

        private boolean containsInlineMath() {
            return markdown != null && DocumentBlockReview.hasInlineMath(markdown);
        }
    }

    public static final class AmbiguousCrop extends IllegalStateException {
        public AmbiguousCrop() {
            this("此区域识别出多种结构，请对照原图手动核对");
        }

        AmbiguousCrop(String message) {
            super(message);
        }
    }

    static String validateMethod(String method) {
        if (method == null || !METHODS.contains(method)) throw new IllegalArgumentException("请选择支持的重新识别方式");
        return method;
    }

    /** An interactive crop can return separate formula and prose sections for manual confirmation. */
    Preview recognizeSingleCrop(byte[] png, DocumentIngestionService.Block source, String method) {
        return recognize(png, source, method, true);
    }

    Preview recognize(byte[] png, DocumentIngestionService.Block source, String method) {
        return recognize(png, source, method, false);
    }

    private Preview recognize(byte[] png, DocumentIngestionService.Block source, String method, boolean interactive) {
        boolean allowMixedFormula = interactive && "formula".equals(source.type());
        boolean codeImage = interactive && "code".equals(source.type()) && DocumentMediaProcessor.epubImageNeedsReview(source);
        List<Piece> pieces = switch (validateMethod(method)) {
            case "ocr" -> {
                var localCode = codeImage ? ocr.localTarget() : null;
                var result = localCode == null ? ocr.recognize(png, TIMEOUT) : ocr.recognize(localCode, png, TIMEOUT, true);
                yield result.blocks().stream().map(block -> new Piece(new Preview(block.text(), "text", method), null, null)).toList();
            }
            case "deepseek_ocr" -> deepSeek(png, method);
            default -> vision(png, source, method);
        };
        boolean display = "formula".equals(source.type()) && (source.presentation() == null
                || !"inline".equals(source.presentation().placement()));
        Preview result = assemble(pieces, method, display, allowMixedFormula, codeImage);
        try {
            DocumentBlockReview.confirm(source, result.contentType(), result.content(), null, null);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IllegalStateException("识别结果未通过当前内容类型校验，请换一种方式或对照原图修改");
        }
        return result;
    }

    /** A corrected cloud draft is for manual review. It has no permission to replace the existing block. */
    static Preview correctedPreview(DocumentStructureClient.Result verified) {
        var result = assemble(visionPieces(verified, "vision"), "vision", true, true, false);
        if (!Set.of("formula", "markdown").contains(result.contentType())) throw new AmbiguousCrop();
        DocumentBlockReview.preview(new DocumentBlockReview.Draft("formula", 0, false,
                result.contentType(), result.content(), null));
        return result;
    }

    private static Preview assemble(List<Piece> pieces, String method, boolean display,
                                    boolean allowMixedFormula, boolean codeImage) {
        var content = pieces.stream().filter(piece -> StringUtils.hasText(piece.preview().content())).toList();
        if (content.isEmpty()) throw new IllegalStateException("此区域未识别到可核对的内容，可换一种识别方式或对照原图修改");
        if (allowMixedFormula && content.size() != pieces.size())
            throw new AmbiguousCrop("截图中仍有未能转写的内容，请调整裁图范围或对照原图修改");
        Preview result;
        if (codeImage) result = codeImagePreview(content, method);
        else if (allowMixedFormula && content.stream().anyMatch(Piece::containsInlineMath)) {
            result = mixedFormulaPreview(content, method);
        } else if (content.stream().allMatch(piece -> "text".equals(piece.preview().contentType()))) {
            result = new Preview(content.stream().map(piece -> piece.preview().content().strip())
                    .collect(Collectors.joining("\n\n")), "text", method);
        } else if (content.size() == 1) {
            result = content.getFirst().preview();
        } else {
            result = display ? mergeNumberedFormula(content) : null;
            if (result == null) {
                if (!allowMixedFormula) throw new AmbiguousCrop();
                result = mixedFormulaPreview(content, method);
            }
        }
        return result;
    }

    private static Preview codeImagePreview(List<Piece> content, String method) {
        var programs = content.stream().map(Piece::preview).filter(p -> "code".equals(p.contentType())).toList();
        if (programs.size() == 1 && content.stream().allMatch(p -> Set.of("text","code").contains(p.preview().contentType())))
            return programs.getFirst(); // Keep the program separate from diagram labels and captions.
        if (!programs.isEmpty() || content.stream().anyMatch(p -> !"text".equals(p.preview().contentType())))
            throw new AmbiguousCrop("插图中包含多个代码块或其他结构，请换一种方式或对照原图编辑代码");
        String text = content.stream().map(p -> p.preview().content()).collect(Collectors.joining("\n"));
        if (!"ocr".equals(method) && (content.size()!=1 || EpubImageOcr.classify(List.of(
                new EpubImageOcr.Piece(text,null,"para",""))).language()==null))
            throw new AmbiguousCrop("未识别出可单独核对的代码，请换用文字 OCR 或对照原图编辑代码");
        return new Preview(text, "code", method);
    }

    private static Preview mixedFormulaPreview(List<Piece> parts, String method) {
        if (parts.stream().noneMatch(piece -> piece.containsInlineMath()
                || "formula".equals(piece.preview().contentType()) && piece.number() == null)) throw new AmbiguousCrop();
        String markdown = parts.stream().map(piece -> switch (piece.preview().contentType()) {
            case "text" -> piece.containsInlineMath() ? piece.markdown().strip()
                    : DocumentMarkdownWriter.literalText(piece.preview().content());
            case "formula" -> piece.number() == null ? "$$\n" + piece.preview().content().strip() + "\n$$"
                    : DocumentMarkdownWriter.literalText("(" + piece.number() + ")");
            default -> throw new AmbiguousCrop("截图还包含其他结构，请调整裁图范围或对照原图修改");
        }).collect(Collectors.joining("\n\n"));
        return new Preview(markdown, "markdown", method);
    }

    private static Preview mergeNumberedFormula(List<Piece> parts) {
        if (parts.size() != 2) return null;
        var formula = parts.getFirst();
        var number = parts.getLast();
        if (formula.number() != null) {
            formula = parts.getLast();
            number = parts.getFirst();
        }
        if (!"formula".equals(formula.preview().contentType()) || formula.number() != null || number.number() == null
                || !isRightHandNumber(formula.rect(), number.rect())) return null;

        Preview preview = formula.preview();
        String latex = preview.content();
        var tag = LATEX_TAG_COMMAND.matcher(latex);
        if (!tag.find()) return new Preview(latex.stripTrailing() + "\n\\tag{" + number.number() + "}", "formula", preview.method());
        var existing = NUMBER_TAG.matcher(latex).region(tag.start(), latex.length());
        if (!existing.lookingAt() || !number.number().equals(tagNumber(existing)) || tag.find())
            return null;
        return preview;
    }

    private static boolean isRightHandNumber(double[] formula, double[] number) {
        if (!validRectangle(formula) || !validRectangle(number) || number[0] < formula[2]) return false;
        double overlap = Math.min(formula[3], number[3]) - Math.max(formula[1], number[1]);
        return overlap >= (number[3] - number[1]) / 2;
    }

    private static boolean validRectangle(double[] box) {
        return box != null && box.length == 4 && Arrays.stream(box).allMatch(Double::isFinite)
                && box[0] >= 0 && box[1] >= 0 && box[0] < box[2] && box[1] < box[3];
    }

    private static Piece piece(Preview preview, double[] rect, String possibleNumber) {
        return piece(preview, rect, possibleNumber, null);
    }

    private static Piece piece(Preview preview, double[] rect, String possibleNumber, String markdown) {
        if (possibleNumber == null) return new Piece(preview, rect, null, markdown);
        String text = possibleNumber.strip();
        String number = parenthesizedNumber(text);
        if (number == null && "formula".equals(preview.contentType())) {
            var sized = SIZED_NUMBER_FRAGMENT.matcher(text);
            var tag = NUMBER_TAG.matcher(text);
            if (sized.matches()) number = normalizeNumber(sized.group(1));
            else if (tag.matches()) number = tagNumber(tag);
        }
        return new Piece(preview, rect, number, markdown);
    }

    private static String parenthesizedNumber(String text) {
        var match = NUMBER_FRAGMENT.matcher(text);
        return match.matches() ? normalizeNumber(match.group(1) == null ? match.group(2) : match.group(1)) : null;
    }

    private static String tagNumber(Matcher tag) {
        String value = tag.group(2).strip();
        if (tag.group(1) != null) return parenthesizedNumber(value);
        return NUMBER_VALUE.matcher(value).matches() ? normalizeNumber(value) : null;
    }

    static String inheritEquationTag(String latex, String published) {
        if (!StringUtils.hasText(latex) || !StringUtils.hasText(published) || LATEX_TAG_COMMAND.matcher(latex).find())
            return latex;
        var command = LATEX_TAG_COMMAND.matcher(published);
        if (!command.find()) return latex;
        int start = command.start();
        if (command.find()) return latex;
        var tag = NUMBER_TAG.matcher(published).region(start, published.length());
        return tag.lookingAt() && tagNumber(tag) != null
                ? latex.stripTrailing() + "\n" + tag.group() : latex;
    }

    private static String normalizeNumber(String raw) {
        return HORIZONTAL_SPACE.matcher(raw).replaceAll("").replace('−', '-').replace('–', '-').replace('—', '-').replace('－', '-');
    }

    private List<Piece> deepSeek(byte[] png, String method) {
        DocumentDeepSeekOcrClient.Result result;
        try {
            var upload = Files.createTempFile("learnhub-block-", ".png");
            try {
                Files.write(upload, png);
                result = deepSeekOcr.recognize(upload, "png", TIMEOUT);
            } finally {
                Files.deleteIfExists(upload);
            }
        } catch (IOException failed) {
            throw new IllegalStateException("暂时无法上传此内容块的截图，请重试");
        }
        if (result.pages().size() != 1 || result.pages().getFirst().index() != 0
                || !"stop".equals(result.pages().getFirst().finishReason()))
            throw new IllegalStateException("DeepSeek OCR 返回的单块结果不完整，请换一种方式或对照原图修改");
        return DocumentDeepSeekOcrPages.parse(1, 1000, 1000, "px", result.pages().getFirst().text(), false)
                .page().blocks().stream().map(block -> {
                    if ("formula".equals(block.type())) {
                        if (!StringUtils.hasText(block.latex()))
                            throw new IllegalStateException("DeepSeek OCR 返回的公式未通过校验，请对照原图修改");
                        return piece(new Preview(block.latex(), "formula", method), block.rect(), block.latex());
                    }
                    var preview = fromMarkdown(block.markdown(), block.cleanText(), block.type(), method);
                    boolean markdownText = "markdown".equals(block.type()) && "text".equals(preview.contentType());
                    return piece(preview, block.rect(), markdownText ? block.rawText() : null,
                            markdownText ? block.markdown() : null);
                }).toList();
    }

    private List<Piece> vision(byte[] png, DocumentIngestionService.Block source, String method) {
        if (DocumentBlockReview.isFigure(source)) {
            var result = vision.analyze(png, "image", TIMEOUT);
            if (!"recognized".equals(result.status()) || result.uncertain()) {
                String message = "unavailable".equals(result.status()) && !result.notes().isEmpty()
                        ? result.notes().getFirst() : "多模态模型未能可靠识别图片中的文字，请对照原图修改";
                throw new IllegalStateException(message);
            }
            String text = StringUtils.hasText(result.questionText()) ? result.questionText() : result.ocrText();
            return List.of(new Piece(new Preview(text, "text", method), null, null));
        }
        var result = "formula".equals(source.type()) ? vision.recognizeFormulaCrop(png, TIMEOUT) : vision.recognizePage(png, TIMEOUT);
        return visionPieces(result, method);
    }

    private static List<Piece> visionPieces(DocumentStructureClient.Result result, String method) {
        return result.blocks().stream().map(block -> switch (block.type()) {
            case "figure", "image" -> new Piece(new Preview("", "text", method), null, null);
            case "formula" -> piece(new Preview(block.latex(), "formula", method), block.rect(), block.latex());
            case "code" -> new Piece(new Preview(block.text(), "code", method), null, null);
            case "table" -> new Piece(table(block, method), null, null);
            case "markdown" -> {
                var preview = fromMarkdown(block.text(), DocumentMarkdownWriter.projectForIndex(block.text()), "markdown", method);
                String markdown = "text".equals(preview.contentType()) ? block.text() : null;
                yield piece(preview, block.rect(), markdown, markdown);
            }
            case "para", "paragraph", "text" -> piece(new Preview(block.text(), "text", method), block.rect(), block.text());
            default -> new Piece(new Preview(block.text(), "text", method), null, null);
        }).toList();
    }

    private static Preview fromMarkdown(String markdown, String text, String type, String method) {
        if ("table".equals(type) || isPipeTable(markdown))
            return new Preview(markdown, "table", method);
        if (StringUtils.hasText(markdown)) {
            var first = MARKDOWN.parse(markdown).getFirstChild();
            if (first instanceof FencedCodeBlock fenced && first.getNext() == null)
                return new Preview(fenced.getLiteral().replaceFirst("\n$", ""), "code", method);
            if (first instanceof IndentedCodeBlock indented && first.getNext() == null)
                return new Preview(indented.getLiteral().replaceFirst("\n$", ""), "code", method);
            if ("code".equals(type)) throw new IllegalStateException("识别出的代码格式不完整，请对照原图修改");
        }
        return new Preview(text, "text", method);
    }

    private static boolean isPipeTable(String markdown) {
        if (!StringUtils.hasText(markdown)) return false;
        var lines = markdown.strip().lines().limit(2).toList();
        return lines.size() == 2 && lines.getFirst().contains("|") && lines.getLast().contains("|")
                && TABLE_SEPARATOR.matcher(lines.getLast().strip()).matches();
    }

    private static Preview table(DocumentStructureClient.Block block, String method) {
        var rows = block.rows();
        if (rows.isEmpty() || rows.getFirst().isEmpty() || block.headerRows() != 1 || !block.merges().isEmpty()
                || StringUtils.hasText(block.caption()) || rows.stream().anyMatch(row -> row.size() != rows.getFirst().size()
                || row.stream().anyMatch(cell -> cell.indexOf('\n') >= 0 || cell.indexOf('\r') >= 0)))
            throw new IllegalStateException("识别出的表格结构较复杂，请对照原图核对");
        var markdown = new StringBuilder();
        for (int index = 0; index < rows.size(); index++) {
            markdown.append(rows.get(index).stream().map(cell -> cell.replace("|", "\\|"))
                    .collect(Collectors.joining(" | ", "| ", " |\n")));
            if (index == 0) markdown.append('|').append(" --- |".repeat(rows.getFirst().size())).append('\n');
        }
        return new Preview(markdown.toString().stripTrailing(), "table", method);
    }
}
