package org.dyh.learnhub.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Recognizes code that an OCR provider has placed in a formula block. */
final class DocumentCodeFromFormula {
    private static final int MAX_CHARS = 4096;
    private static final String IDENTIFIER = "[A-Za-z_$][\\w$]*";
    private static final String MEMBER = IDENTIFIER + "(?:\\." + IDENTIFIER + ")*";
    private static final String XML_NAME = "[A-Za-z_][\\w:.-]*";
    private static final String XML_ATTRIBUTES = "(?:\\s+" + XML_NAME + "\\s*=\\s*(?:\"[^\"<>]*\"|'[^'<>]*'))*";
    private static final Pattern XML_DECLARATION = Pattern.compile(
            "<\\?xml\\s+version\\s*=\\s*(['\"])1\\.[01]\\1"
            + "(?:\\s+encoding\\s*=\\s*(['\"])[A-Za-z][\\w.-]*\\2)?"
            + "(?:\\s+standalone\\s*=\\s*(['\"])(?:yes|no)\\3)?\\s*\\?>");
    private static final Pattern XML_ELEMENT = Pattern.compile(
            "<(" + XML_NAME + ")" + XML_ATTRIBUTES + "\\s*(?:/>|>[\\s\\S]*</\\1\\s*>)"
            + "|</" + XML_NAME + "\\s*>"
            + "|<" + XML_NAME + "\\s+" + XML_NAME + "\\s*=\\s*(?:\"[^\"<>]*\"|'[^'<>]*')" + XML_ATTRIBUTES + "\\s*>");
    private static final Pattern JSP_LINE = Pattern.compile(
            "<%(?:[=@!]|--)?[^\\r\\n]+?%>(?:\\h*<(?:br|hr)\\h*/?>)?");
    private static final Pattern CODE_LINE = Pattern.compile(
            "(?:(?:else\\h+)?if|for|while|switch|catch|synchronized)\\h*\\(.+\\)\\h*\\{"
            + "|(?:try|finally|else|do)\\h*\\{"
            + "|(?:package|import)\\h+" + IDENTIFIER + "(?:\\." + IDENTIFIER + ")+(?:\\.\\*)?\\h*;"
            + "|(?:public\\h+|private\\h+|protected\\h+|static\\h+|final\\h+|abstract\\h+)*"
            + "(?:class|enum|interface|record)\\h+" + IDENTIFIER + "(?:\\h+[^{}]+)?\\h*\\{"
            + "|(?:public\\h+|private\\h+|protected\\h+|static\\h+|final\\h+)*"
            + "(?:boolean|byte|char|short|int|long|float|double|String|Object|var)"
            + "\\h+" + IDENTIFIER + "(?:\\h*=\\h*.+)?\\h*;"
            + "|" + MEMBER + "\\h*=\\h*(?:null|true|false)\\h*;"
            + "|(?:return|throw)\\h+[^;]+;"
            + "|" + IDENTIFIER + "(?:\\." + IDENTIFIER + ")+\\h*\\(.*\\)\\h*;");
    private static final Pattern CLOSING_BRACE = Pattern.compile("}[;]?");
    private static final String PYTHON_NAME = "[A-Za-z_]\\w*";
    private static final String PYTHON_MEMBER = PYTHON_NAME + "(?:\\." + PYTHON_NAME + ")*";
    private static final String PYTHON_VALUE = "(?:" + PYTHON_MEMBER + "|-?\\d+(?:\\.\\d+)?)";
    private static final String PYTHON_STRING =
            "(?:[rR]?(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*+\"|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*+'))";
    private static final Pattern PYTHON_LINE = Pattern.compile(
            "(?:if|elif|while)\\h+" + PYTHON_VALUE + "\\h*(?:==|!=|<=|>=)\\h*" + PYTHON_VALUE + "\\h*:"
            + "|" + PYTHON_NAME + "\\h*=\\h*" + PYTHON_NAME + "(?:\\." + PYTHON_NAME + ")+\\h*\\(\\h*"
            + PYTHON_STRING + "(?:\\h*,\\h*(?:" + PYTHON_STRING + "|" + PYTHON_VALUE + "))*+\\h*\\)"
            + "(?:\\." + PYTHON_NAME + "\\(\\))*");
    private static final Pattern CODE_WRAPPER = Pattern.compile(
            "(?<![\\w$])\\\\(?:texttt|mathtt|mathrm|text|operatorname)"
            + "\\{((?:\\\\[{}%_$#&]|[^{}\\\\])*)\\}(?![\\w$])");
    private static final Pattern TEX_SPACE = Pattern.compile("\\\\(?:(?:qquad|quad)(?![A-Za-z])|[,;: ])");
    private static final Pattern TEX_LITERAL = Pattern.compile("\\\\([{}%_$#&])");

    private DocumentCodeFromFormula() { }

    record Snippet(String code, String language) { }

    static Snippet detect(String sourceText, String latex) {
        var original = recognize(sourceText, true);
        if (original != null) return original;
        var candidate = unwrapLatex(latex);
        if (candidate == null || sourceText != null && !sourceText.isBlank() && !sourceText.strip().equals(latex.strip()))
            return null;
        return recognize(candidate, candidate.equals(latex.strip()));
    }

    private static Snippet recognize(String code, boolean literal) {
        if (code == null || code.isBlank() || code.length() > MAX_CHARS) return null;
        if (code.codePoints().anyMatch(cp -> cp == 0xfffd || Character.getType(cp) == Character.PRIVATE_USE
                || Character.isISOControl(cp) && cp != '\n' && cp != '\r' && cp != '\t')) return null;
        String source = code.strip();
        var declaration = XML_DECLARATION.matcher(source);
        if ((declaration.lookingAt() && (declaration.end() == source.length()
                || XML_ELEMENT.matcher(source.substring(declaration.end()).strip()).matches()))
                || XML_ELEMENT.matcher(source).matches())
            return new Snippet(code, "xml");
        var lines = source.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        if (lines.stream().allMatch(line -> JSP_LINE.matcher(line).matches())) return new Snippet(code, "jsp");
        if (lines.stream().anyMatch(DocumentCodeFromFormula::isCodeLine)
                && lines.stream().allMatch(line -> isCodeLine(line) || CLOSING_BRACE.matcher(line).matches()))
            return new Snippet(code, "java");
        if (literal && lines.stream().allMatch(line -> PYTHON_LINE.matcher(line).matches()))
            return new Snippet(code, "python");
        return null;
    }

    private static boolean isCodeLine(String line) {
        // A closing brace can precede "else", "catch" or "finally" on the same line.
        return CODE_LINE.matcher(line.startsWith("}") ? line.substring(1).stripLeading() : line).matches();
    }

    private static String unwrapLatex(String latex) {
        if (latex == null || latex.length() > MAX_CHARS || latex.isBlank()) return null;
        String code = latex.strip();
        if (code.length() > 4 && (code.startsWith("$$") && code.endsWith("$$")
                || code.startsWith("\\(") && code.endsWith("\\)") || code.startsWith("\\[") && code.endsWith("\\]")))
            code = code.substring(2, code.length() - 2).strip();
        code = TEX_SPACE.matcher(code).replaceAll(" ");
        code = CODE_WRAPPER.matcher(code).replaceAll(match -> Matcher.quoteReplacement(match.group(1)));
        code = TEX_LITERAL.matcher(code).replaceAll("$1");
        // Unhandled math commands and incomplete transcriptions stay available for review.
        return code.indexOf('\\') < 0 ? code : null;
    }
}
