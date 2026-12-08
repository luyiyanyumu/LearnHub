package org.dyh.learnhub.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Gates indexing separately from image classification; a fenced program need not be a review item. */
final class EpubOcrConfidence {
    static final int VERSION = 2;
    static final String LOW = "OCR 置信度偏低";
    static final String CONFLICT = "不同识别结果的关键符号不一致";
    static final String SYMBOL = "关键符号可能误识";
    static final String PARTIAL = "图片中仍有未通过质量检查的文字块";
    private static final double CODE_SINGLE = .92;
    private static final double CODE_AGREEMENT = .82;
    private static final double TEXT = .75;
    private static final String QUOTED = "\"(?:[^\"\\\\\\n]++|\\\\.)*+\"|'(?:[^'\\\\\\n]++|\\\\.)*+'";
    private static final Pattern STRINGS = Pattern.compile("//[^\\n]*|/\\*(?s:.*?)\\*/|" + QUOTED);
    private static final Pattern SUSPECT = Pattern.compile(
            "[，；（）【】［］｛｝＝＋－×÷“”‘’]|\\\\(?:[{}]|(?:begin|end|mathrm|mathbf|mathsf|mathtt|text|textsf|texttt|operatorname|frac|sqrt|left|right|times|aligned)\\b)"
            + "|\\b(?:lnt|vo1d|pr1ntf|wh1le|retum)\\b|\\b0[xX](?![\\da-fA-F])");
    private static final Pattern AMBIGUOUS = Pattern.compile(
            "(?:\\+\\+|--)[+*\\-/]|[*/](?:\\+\\+|--)|\\[\\s*[OlI]\\s*]|\\breturn\\s+[OlI]\\s*;");
    private static final Pattern PREPROCESSOR = Pattern.compile("(?m)^\\h*#\\h*([A-Za-z_]\\w*)");
    private static final Set<String> DIRECTIVES = Set.of("include","include_next","define","undef","ifdef","ifndef","if",
            "elif","elifdef","elifndef","else","endif","pragma","line","warning","error","embed","import");
    // Keep every non-whitespace token, grouping identifiers, literals and operators so that a ++ and a + + differ.
    private static final Pattern CRITICAL = Pattern.compile(
            "//[^\\n]*|/\\*.*?\\*/|" + QUOTED + "|[\\p{L}_$][\\p{L}\\p{N}_$]*|\\d[.\\w]*"
            + "|\\+\\+|--|->|&&|\\|\\||<<=?|>>=?|[=!<>+*%&|^/-]=|\\S");

    private EpubOcrConfidence() { }

    static String codeReason(String text, Double score, boolean agrees, boolean conflict, boolean weakPieces) {
        if (text == null || text.isBlank() || !"accepted".equals(DocumentIngestionService.quality(text,1.0,true))) return SYMBOL;
        if (conflict) return CONFLICT;
        if (score == null || !Double.isFinite(score) || score < (agrees ? CODE_AGREEMENT : CODE_SINGLE)
                || weakPieces && !agrees) return LOW;
        String syntax = STRINGS.matcher(text).replaceAll(" ");
        if (SUSPECT.matcher(syntax).find() || danglingDirective(syntax)) return SYMBOL;
        if (!agrees && AMBIGUOUS.matcher(syntax).find()) return SYMBOL;
        return "";
    }

    static String legacyTextReason(String text, Double score, int accepted, int rejected) {
        if (rejected > 0 && accepted > 0) return PARTIAL; // Earlier reports store only the accepted subset.
        if (text==null || text.isBlank()) return rejected > 0 ? PARTIAL : "";
        if (score == null || !Double.isFinite(score) || score < TEXT
                || !"accepted".equals(DocumentIngestionService.quality(text,score))) return LOW;
        if (SUSPECT.matcher(STRINGS.matcher(text).replaceAll(" ")).find() && looksLikeProgram(text)) return SYMBOL;
        return "";
    }

    private static boolean looksLikeProgram(String text) {
        return text.contains("#include") || text.contains("return ") || text.contains("int ") || text.contains("printf(");
    }

    private static boolean danglingDirective(String source) {
        Matcher matcher=PREPROCESSOR.matcher(source);
        while (matcher.find()) {
            String token=matcher.group(1);
            if (!DIRECTIVES.contains(token) && (token.startsWith("ifndef") || token.startsWith("ifdef")
                    || token.startsWith("define") || token.startsWith("include"))) return true;
        }
        return false;
    }

    static List<String> critical(String line) {
        List<String> result=new ArrayList<>();
        var matcher=CRITICAL.matcher(line);
        while (matcher.find()) {
            String token=matcher.group();
            if (token.startsWith("//") || token.startsWith("/*")) continue;
            result.add(token);
        }
        return result;
    }
}
