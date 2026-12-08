package org.dyh.learnhub.service;

import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Presentation;

/** Apply a human review to a saved OCR block while keeping its source identity and geometry. */
public final class DocumentBlockReview {
    static final String EXCLUDED = "review_excluded";
    static final String PUBLISHED_FORMULA_EXCLUSION = "published_formula_exclusion";
    static final String ORIGINAL = "review_original";
    private static final String INSERTED_IMAGE = "已按图片插入";
    private static final String KEEP_LOCAL_SCAN_ORIGINAL = "已保留原图与已收录文字";
    static final String CONFIRMED = "已人工核对";
    static final String FORMULA_AGREEMENT = "已通过重新识别一致性核对";
    static final String CLOUD_FORMULA_REVIEW = "已由云端模型对照原图核对";
    private static final Set<String> COVERAGE_MARKERS = Set.of("deepseek_ocr_truncated", "character_limit", "ocr_required");
    private static final Set<String> TEXT_TYPES = Set.of("para", "paragraph", "text", "markdown", "heading",
            "list", "list_item", "bullet", "quote", "blockquote", "caption", "title");
    private static final Set<String> PLACEHOLDERS = Set.of("[图片未能提取，请查看原文]", "[公式待核对]",
            "[公式待核对，请查看原文]", "（无可展示文字）");
    private static final Pattern DISPLAY_MATH = Pattern.compile("(?m)^\\$\\$([^$]*?)\\$\\$[ \\t]*$");
    private static final Pattern CODE_FENCE = Pattern.compile("(`{3,}|~{3,})([A-Za-z0-9_+-]{0,32})[ \\t]*\\n([\\s\\S]*?)\\n\\1");
    private static final Pattern INLINE_MATH = Pattern.compile(
            "\\\\\\((?<round>(?:[^\\\\\\n]++|\\\\(?!\\))[^\\n])*+)\\\\\\)"
                    + "|\\$(?![\\s$])(?<dollar>(?:[^$\\\\\\n]++|\\\\[^\\n])*+)(?<!\\s)\\$(?![\\d$])"
                    + "|\\\\[\\p{Punct}]|\\$");

    private DocumentBlockReview() { }

    public record Draft(String blockType, int blockLevel, boolean inlineFormula,
                        String contentType, String content, String language) { }

    /** Project the edited fragment without needing the stored document or its source image. */
    public static String preview(Draft draft) {
        if (draft == null) throw new IllegalArgumentException("请提供待预览的核对内容");
        String sourceType = StringUtils.hasText(draft.blockType()) ? draft.blockType() : "para";
        var presentation = draft.inlineFormula() && "formula".equals(sourceType)
                ? new Presentation(null, "inline", null, null, null, null) : null;
        var source = new Block("preview", sourceType, "", "", 1, null, 0, 0, null, "", false,
                -1, -1, draft.blockLevel(), null, null, null, null, null, -1, -1, presentation);
        try {
            var confirmed = confirm(source, draft.contentType(), draft.content(), draft.language(), null);
            return DocumentMarkdownWriter.contentMarkdown(confirmed);
        } catch (IllegalStateException invalidFormula) {
            throw new IllegalArgumentException(invalidFormula.getMessage(), invalidFormula);
        }
    }

    static boolean isFigure(Block block) {
        return "figure".equals(block.type()) || "image".equals(block.type());
    }

    static boolean isPublishedFormulaExclusion(Block block) {
        return PUBLISHED_FORMULA_EXCLUSION.equals(block.type()) && EXCLUDED.equals(block.quality()) && !block.indexed();
    }

    static boolean isResolved(Block block) {
        return automaticFormulaDecision(block) != null || EXCLUDED.equals(block.quality()) || ORIGINAL.equals(block.quality())
                || DocumentDecorativeReview.QUALITY.equals(block.quality())
                || DocumentDecorativeReview.ORIGINAL_IMAGE_FRAGMENT.equals(block.quality())
                || DocumentDecorativeReview.SCAN_ARTIFACT.equals(block.quality());
    }

    static boolean hasLocalScanDecision(Block block) {
        return hasManualDecision(block) || automaticFormulaDecision(block) != null
                || block.latexMessage() != null && block.latexMessage().endsWith("；" + CONFIRMED);
    }

    static boolean hasManualDecision(Block block) {
        return EXCLUDED.equals(block.quality()) || ORIGINAL.equals(block.quality()) || CONFIRMED.equals(block.latexMessage())
                || DocumentMediaProcessor.localScanBlock(block) && block.latexMessage() != null
                && (block.latexMessage().endsWith("；" + CONFIRMED)
                    || block.latexMessage().endsWith("；" + KEEP_LOCAL_SCAN_ORIGINAL));
    }

    static String automaticFormulaDecision(Block block) {
        if (!"formula".equals(block.type()) || !"recognized".equals(block.latexStatus()) || block.latexMessage() == null)
            return null;
        String message = block.latexMessage();
        String lastDecision = message.substring(message.lastIndexOf('；') + 1);
        return FORMULA_AGREEMENT.equals(lastDecision) || CLOUD_FORMULA_REVIEW.equals(lastDecision) ? lastDecision : null;
    }

    static void requireContentBlock(Block block) {
        if (PUBLISHED_FORMULA_EXCLUSION.equals(block.type()))
            throw new IllegalArgumentException("此项是已记录的旧版公式排除决定");
        if (COVERAGE_MARKERS.contains(String.valueOf(block.quality())) || "page_break".equals(block.type()))
            throw new IllegalArgumentException("此项是清洗覆盖提示，请继续清洗对应页面");
    }

    static void verifyReviewable(Block block) {
        requireContentBlock(block);
        if (isResolved(block) || block.indexed() && !"needs_review".equals(block.latexStatus())
                && !DocumentMediaProcessor.localScanNeedsReview(block))
            throw new IllegalStateException("该内容块已处理，请刷新清洗报告");
    }

    static Block exclude(Block block, String verifiedSource) {
        return exclude(block, verifiedSource, "已人工排除");
    }

    static Block excludeOcrNoise(Block block) {
        return exclude(block, null, "已由 AI 对照原文排除 OCR 噪声");
    }

    private static Block exclude(Block block, String verifiedSource, String decision) {
        return replacement(block, block.type(), block.cleanText(), EXCLUDED, false, verifiedSource,
                block.latex(), null, decision, null, withoutQuestion(block.presentation()));
    }

    static Block keepImage(Block block, String verifiedSource) {
        if (DocumentMediaProcessor.localScanNeedsReview(block)) {
            return replacement(block, block.type(), block.cleanText(), block.indexed() ? block.quality() : ORIGINAL,
                    block.indexed(), verifiedSource, block.latex(), block.latexStatus(), KEEP_LOCAL_SCAN_ORIGINAL,
                    block.markdown(), block.presentation());
        }
        return replacement(block, block.type(), "", ORIGINAL, false, verifiedSource,
                null, null, "已保留原图", null, withoutQuestion(block.presentation()));
    }

    static Block insertImage(Block block, String verifiedSource, boolean savedAsset) {
        var previous = block.presentation();
        var presentation = new Presentation(null, "block",
                savedAsset && previous != null ? previous.widthPx() : null,
                savedAsset && previous != null ? previous.heightPx() : null,
                previous == null ? null : previous.align(), previous == null ? null : previous.sourceRef());
        return replacement(block, "figure", "", ORIGINAL, false, verifiedSource,
                null, null, INSERTED_IMAGE, null, presentation);
    }

    static boolean isInsertedImage(Block block) {
        return isFigure(block) && ORIGINAL.equals(block.quality()) && !block.indexed()
                && block.src() != null && block.src().matches("assets/[a-f0-9]{64}\\.png")
                && block.latexMessage() != null && (INSERTED_IMAGE.equals(block.latexMessage())
                || block.latexMessage().endsWith("；" + INSERTED_IMAGE));
    }

    static Block confirm(Block block, String contentType, String content, String language, String verifiedImage) {
        return confirm(block, contentType, content, language, verifiedImage, CONFIRMED);
    }

    static Block confirmSelection(Block block, DocumentBlockRecognition.Preview candidate, String verifiedImage) {
        String type = candidate == null ? null : candidate.contentType();
        String content = candidate == null ? null : candidate.content();
        if (candidate != null && (!StringUtils.hasText(content) || content.length() > 32_000 || !StringUtils.hasText(type)))
            throw new IllegalArgumentException("重新识别候选缺少可核对内容");
        String language = null;
        if ("code".equals(type)) {
            var fence = CODE_FENCE.matcher(normalized(content).strip());
            if (fence.matches()) {
                if (!fence.group(2).isEmpty()) language = fence.group(2);
                content = fence.group(3);
            }
        }
        if ("formula".equals(block.type()) && candidate != null && !"formula".equals(type))
            throw new IllegalArgumentException("重新识别改变了公式类型，请打开单项核对");
        if ("formula".equals(type) || "formula".equals(block.type())) {
            String latex = candidate == null ? block.latex() : content;
            if (!StringUtils.hasText(latex) || latex.contains("?") || latex.contains("？"))
                throw new IllegalArgumentException("公式缺少完整的 LaTeX，请打开单项核对");
        }
        var confirmed = confirm(block, type, content, language, verifiedImage);
        if (!StringUtils.hasText(DocumentMarkdownWriter.indexMarkdown(confirmed, DocumentMarkdownWriter.contentMarkdown(confirmed))))
            throw new IllegalArgumentException("核对后的内容没有可收录文字，请打开单项核对");
        return confirmed;
    }

    static Block confirmMatchingFormula(Block block, String recognized) {
        if (!sameFormulaText(block.latex(), recognized)) return null;
        String original = normalized(block.latex()).strip();
        // The recognition prompt uses a question mark as an unreadable glyph placeholder.
        if (original.contains("?") || original.contains("？")) return null;
        try {
            verifyReviewable(block);
            return confirm(block, "formula", original, null, null, FORMULA_AGREEMENT);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    static boolean cloudFormulaReviewable(Block block) {
        if (!"formula".equals(block.type()) || !StringUtils.hasText(block.latex())
                || block.latex().contains("?") || block.latex().contains("？")) return false;
        try {
            verifyReviewable(block);
            String latex = normalized(block.latex());
            validateReviewContent(latex);
            validateFormulaContent(latex.strip());
            return true;
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return false;
        }
    }

    static Block confirmCloudReviewedFormula(Block block, String verifiedLatex) {
        if (verifiedLatex == null || !verifiedLatex.equals(block.latex()) || !cloudFormulaReviewable(block)) return null;
        return replacement(block, "formula", normalized(verifiedLatex).strip(), "accepted", true, block.src(), verifiedLatex,
                "recognized", CLOUD_FORMULA_REVIEW, null, block.presentation());
    }

    static boolean sameFormulaText(String first, String second) {
        return StringUtils.hasText(first) && StringUtils.hasText(second)
                && normalized(first).strip().equals(normalized(second).strip());
    }

    private static Block confirm(Block block, String contentType, String content, String language, String verifiedImage, String formulaDecision) {
        String kind = kindOf(block);
        String type = contentType == null ? kind : contentType;
        if (content == null && !type.equals(kind))
            throw new IllegalArgumentException("请填写按新类型核对后的内容");
        if (isFigure(block) && !"text".equals(type))
            throw new IllegalArgumentException("图片可核对图内文字、保留原图或排除");
        if (DocumentMediaProcessor.localScanNeedsReview(block) && !("code".equals(block.type()) ? "code" : "text").equals(type))
            throw new IllegalArgumentException("仅支持核对图片文字、保留原图或排除图片文字");

        String text = content == null ? savedContent(block, kind) : normalized(content);
        validateReviewContent(text);

        Presentation presentation = block.presentation();
        if (isFigure(block)) {
            // The reviewed transcription can stand on its own when the old image reference is unusable.
            if (verifiedImage == null)
                return replacement(block, "para", text, "accepted", true, null, null, null, CONFIRMED, null, null);
            Presentation source = presentation == null ? new Presentation(null, "block", null, null, null, null) : presentation;
            var withText = new Presentation(source.groupId(), source.placement(), source.widthPx(),
                    source.heightPx(), source.align(), source.sourceRef(), text);
            return replacement(block, block.type(), text, "accepted", true, verifiedImage, null, null, CONFIRMED, null, withText);
        }
        return switch (type) {
            case "formula" -> {
                String latex = text.strip();
                validateFormulaContent(latex);
                yield replacement(block, type, latex, "accepted", true, block.src(), latex, "recognized",
                        formulaDecision, null, kind.equals(type) ? presentation : null);
            }
            case "code" -> {
                if (language != null && !language.matches("[A-Za-z0-9_+-]{0,32}"))
                    throw new IllegalArgumentException("代码语言标记无效");
                String markup = content == null && language == null && isFencedCode(block.markdown())
                        ? block.markdown() : DocumentMarkdownWriter.fenced(text, language == null && kind.equals(type)
                                ? fencedLanguage(block.markdown()) : language);
                yield accepted(block, type, text, null, markup, DocumentMediaProcessor.localScanBlock(block) ? block.presentation() : null);
            }
            case "table" -> {
                String markup;
                if (content == null && text.stripLeading().toLowerCase(Locale.ROOT).startsWith("<table")) {
                    // Original HTML tables keep their row/column spans and caption.
                    markup = DocumentMarkdownWriter.safeMarkdown(text);
                } else {
                    String sanitized = reviewedPipeTable(text);
                    markup = content == null ? text : sanitized;
                }
                yield accepted(block, type, markup, null, markup, null);
            }
            case "markdown" -> {
                String markup = validateMixedMarkdown(text);
                yield accepted(block, type, DocumentMarkdownWriter.projectForIndex(markup), null, markup, null);
            }
            case "text" -> {
                String originalType = String.valueOf(block.type());
                boolean keepType = TEXT_TYPES.contains(originalType) || originalType.matches("heading[1-6]");
                // Render edits as literal prose. Keep the approved existing Markdown layout when unchanged.
                String markup = content == null && keepType && StringUtils.hasText(block.markdown())
                        ? block.markdown() : null;
                yield accepted(block, keepType ? originalType : "para", text, null, markup, keepType ? presentation : null);
            }
            default -> throw new IllegalArgumentException("核对内容类型无效");
        };
    }

    private static void validateReviewContent(String text) {
        if (!StringUtils.hasText(text) || text.length() > 32_000
                || PLACEHOLDERS.contains(text.strip()) || text.codePoints().anyMatch(cp -> cp < 32 && cp != '\n' && cp != '\t' || cp == 127))
            throw new IllegalArgumentException("请对照原文填写 1 至 32000 字的有效内容");
    }

    private static void validateFormulaContent(String latex) {
        if (DocumentCodeFromFormula.detect(latex, latex) != null)
            throw new IllegalArgumentException("此内容看起来是程序代码，请选择代码类型核对");
        FormulaRecognitionService.validateLatex(latex);
    }

    static boolean hasInlineMath(String markdown) {
        return INLINE_MATH.matcher(markdown).results()
                .anyMatch(match -> match.group("round") != null || match.group("dollar") != null);
    }

    static String validateMixedMarkdown(String content) {
        String markdown = normalized(content);
        validateReviewContent(markdown);
        var fragments = new ArrayList<String>();
        var display = DISPLAY_MATH.matcher(markdown);
        boolean hasFormula = false;
        int cursor = 0;
        while (display.find()) {
            appendReviewedProse(markdown.substring(cursor, display.start()), fragments);
            String latex = display.group(1).strip();
            validateFormulaContent(latex);
            fragments.add("$$\n" + latex + "\n$$");
            cursor = display.end();
            hasFormula = true;
        }
        hasFormula |= appendReviewedProse(markdown.substring(cursor), fragments);
        if (!hasFormula) throw new IllegalArgumentException("请使用 LaTeX 定界符标记需渲染的公式");
        return String.join("\n\n", fragments);
    }

    private static boolean appendReviewedProse(String fragment, List<String> output) {
        String prose = fragment.strip();
        if (prose.isEmpty()) return false;
        var math = INLINE_MATH.matcher(prose);
        var withoutMath = new StringBuilder(prose.length());
        boolean hasFormula = false;
        while (math.find()) {
            String latex = math.group("round") == null ? math.group("dollar") : math.group("round");
            if (latex != null) {
                validateFormulaContent(latex.strip());
                math.appendReplacement(withoutMath, "公式");
                hasFormula = true;
            } else if ("$".equals(math.group()) || "\\(".equals(math.group())) {
                throw new IllegalArgumentException("公式定界符未闭合，请补全公式或转义正文中的定界符");
            }
        }
        try {
            DocumentMarkdownWriter.validateReviewProse(math.appendTail(withoutMath).toString());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("公式和正文中含有不支持的 Markdown 结构", invalid);
        }
        output.add(prose);
        return hasFormula;
    }

    private static String kindOf(Block block) {
        return switch (String.valueOf(block.type())) {
            case "formula", "table", "code" -> block.type();
            case "codeblock" -> "code";
            default -> "text";
        };
    }

    private static String savedContent(Block block, String kind) {
        if ("formula".equals(kind)) return block.latex();
        if ("table".equals(kind) && StringUtils.hasText(block.markdown())) return normalized(block.markdown());
        if (isFigure(block) && block.presentation() != null && StringUtils.hasText(block.presentation().questionText()))
            return normalized(block.presentation().questionText());
        return normalized(StringUtils.hasText(block.cleanText()) ? block.cleanText() : block.rawText());
    }

    private static String normalized(String text) {
        return text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static boolean isFencedCode(String value) {
        return value != null && (value.startsWith("```") || value.startsWith("~~~"));
    }

    private static String fencedLanguage(String markdown) {
        if (!isFencedCode(markdown)) return null;
        String opening = markdown.split("\n", 2)[0];
        String language = opening.replaceFirst("^[`~]+", "").strip();
        return language.matches("[A-Za-z0-9_+-]{1,32}") ? language : null;
    }

    private static String reviewedPipeTable(String text) {
        var lines = text.strip().lines().map(String::strip).toList();
        if (lines.size() < 2 || lines.stream().anyMatch(line -> !line.contains("|")))
            throw invalidTable();
        var header = cells(lines.getFirst());
        var separator = cells(lines.get(1));
        if (header.isEmpty() || header.stream().allMatch(String::isBlank) || separator.size() != header.size()
                || separator.stream().anyMatch(cell -> !cell.matches(":?-+:?"))) throw invalidTable();
        var output = new ArrayList<String>();
        output.add(tableLine(header.stream().map(DocumentMarkdownWriter::inlineText).toList()));
        output.add(tableLine(separator));
        for (String line : lines.subList(2, lines.size())) {
            var row = cells(line);
            if (row.size() != header.size()) throw invalidTable();
            output.add(tableLine(row.stream().map(DocumentMarkdownWriter::inlineText).toList()));
        }
        return String.join("\n", output);
    }

    private static List<String> cells(String line) {
        var result = new ArrayList<String>();
        var cell = new StringBuilder();
        for (int i = line.startsWith("|") ? 1 : 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '\\' && i + 1 < line.length() && line.charAt(i + 1) == '|') {
                cell.append('|');
                i++;
            } else if (ch == '|') {
                result.add(cell.toString().strip());
                cell.setLength(0);
                if (i == line.length() - 1) return result;
            } else cell.append(ch);
        }
        result.add(cell.toString().strip());
        return result;
    }

    private static String tableLine(List<String> cells) {
        return "| " + String.join(" | ", cells) + " |";
    }

    private static IllegalArgumentException invalidTable() {
        return new IllegalArgumentException("请填写带表头、分隔行和一致列数的 Markdown 表格");
    }

    private static Block accepted(Block block, String type, String text, String latex, String markup,
                                  Presentation presentation) {
        return replacement(block, type, text, "accepted", true, block.src(), latex,
                latex == null ? null : "recognized", CONFIRMED, markup, presentation);
    }

    private static Presentation withoutQuestion(Presentation p) {
        return p == null || p.questionText() == null ? p
                : new Presentation(p.groupId(), p.placement(), p.widthPx(), p.heightPx(), p.align(), p.sourceRef());
    }

    private static Block replacement(Block block, String type, String text, String quality, boolean indexed,
                                     String src, String latex, String latexStatus, String decision, String markup,
                                     Presentation presentation) {
        String message = block.id().endsWith("-local-scan") && StringUtils.hasText(block.latexMessage())
                ? block.latexMessage() + "；" + decision : decision;
        return new Block(block.id(), type, block.rawText(), text, block.page(), block.rect(), block.width(), block.height(),
                block.confidence(), quality, indexed, -1, -1, block.level(), src, latex, latexStatus, message, markup, -1, -1, presentation);
    }
}
