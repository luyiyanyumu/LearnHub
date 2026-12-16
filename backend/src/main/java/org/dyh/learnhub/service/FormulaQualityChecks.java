package org.dyh.learnhub.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Conservative OCR checks. A mismatch is a reason to reread the crop, never to rewrite its numbers. */
final class FormulaQualityChecks {
    private static final Pattern COMPLEX = Pattern.compile(
            "[_^'′\\r\\n]|\\\\(?:\\\\|(?:begin|[dtc]?frac|sqrt|overline|underline|bar|hat|widehat|tilde|widetilde|"
                    + "vec|overset|underset|stackrel|overbrace|underbrace|tag|sum|prod|i*int|oint|lim|prime|"
                    + "left|right|binom|substack|over|hline|hdashline)(?![a-zA-Z]))");
    private static final Pattern MISSING_ARGUMENT = Pattern.compile(
            "(?<!\\\\)[_^]\\s*(?:[_^}]|$)|\\\\(?:[dt]?frac|sqrt|bar|overline|hat|vec)\\s*(?:\\{\\s*}|$)"
                    + "|\\\\[dt]?frac\\s*\\{[^{}]*}\\s*(?:\\{\\s*}|$)");
    private static final Pattern ENVIRONMENT = Pattern.compile("\\\\(begin|end)\\s*\\{([^{}]+)}");
    private static final Pattern COLUMNS = Pattern.compile("^\\s*\\{((?:[lcr|:\\s]|@\\{[^{}]*+})++)}");
    private static final Pattern SEPARATOR = Pattern.compile("\\\\\\\\(?:\\s*\\[[^]\\r\\n]{1,32}])?|\\\\.|[{}&]");
    private static final Pattern RULE = Pattern.compile("\\\\(?:hline|hdashline)\\b");
    private static final Pattern SPACING = Pattern.compile("\\s|&|\\\\(?:q?quad\\b|[,;:! ])");
    private static final Pattern ENCODED = Pattern.compile("([+-]?\\d{1,18})(?:\\\\(?:long)?rightarrow|\\\\to|→)([01]{2,62})");
    private static final Pattern BITS = Pattern.compile("(\\\\chi|χ|\\+)?([01]{1,62})");

    private FormulaQualityChecks() { }

    static boolean requiresVisualCheck(String latex) {
        return latex != null && COMPLEX.matcher(latex).find();
    }

    static String problem(String latex) {
        try {
            FormulaRecognitionService.validateLatex(latex);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return invalid.getMessage();
        }
        if (latex.contains("\\text{?}") || latex.contains("？")) return "公式有无法辨认的字符，请核对原图";
        if (MISSING_ARGUMENT.matcher(latex).find()) return "请核对上下标、分式或修饰符是否缺少内容";

        // Count only each environment's own cells. A nested matrix occupies one parent cell.
        var stack = new ArrayDeque<StringBuilder>();
        var environments = ENVIRONMENT.matcher(latex);
        int start = 0;
        while (environments.find()) {
            if (!stack.isEmpty()) stack.peek().append(latex, start, environments.start());
            start = environments.end();
            if ("begin".equals(environments.group(1))) {
                stack.push(new StringBuilder());
                continue;
            }
            String name = environments.group(2);
            StringBuilder body = stack.pop();
            if ("array".equals(name) || name.endsWith("matrix")) {
                String issue = checkRows(body.toString(), "array".equals(name));
                if (!issue.isEmpty()) return issue;
            }
            if (!stack.isEmpty()) stack.peek().append('X');
        }
        return "";
    }

    private static String checkRows(String body, boolean array) {
        int columns = 0;
        if (array) {
            var spec = COLUMNS.matcher(body);
            if (!spec.find()) return ""; // Leave extended column formats to the renderer.
            columns = spec.group(1).replaceAll("@\\{[^{}]*}|[|:\\s]", "").length();
            body = body.substring(spec.end());
        }
        var rows = new ArrayList<String>();
        var separator = SEPARATOR.matcher(body + "\\\\");
        int depth = 0, start = 0, cells = 1;
        while (separator.find()) {
            String token = separator.group();
            if ("{".equals(token)) depth++;
            if ("}".equals(token)) depth--;
            if (depth != 0) continue;
            if ("&".equals(token)) cells++;
            if (!token.startsWith("\\\\")) continue;
            String row = body.substring(start, separator.start());
            start = separator.end();
            if (!RULE.matcher(row).replaceAll("").isBlank()) {
                rows.add(row);
                if (array && cells > columns)
                    return "竖式或数组第 " + rows.size() + " 行有 " + cells + " 格，列格式只声明了 " + columns + " 列，请检查漏位和列对齐";
                if (!array && rows.size() == 1) columns = cells;
                if (!array && cells != columns)
                    return "矩阵第 " + rows.size() + " 行与首行列数不同，请核对原图及空单元格";
            }
            cells = 1;
        }
        return array ? checkBinary(body, rows) : "";
    }

    private static String checkBinary(String body, List<String> rows) {
        boolean signed = body.contains("符号位") || body.contains("补码");
        if (!signed && !body.contains("二进制")) return "";
        var operands = new ArrayList<String>();
        boolean addition = body.contains("加数");
        boolean belowRule = false;
        boolean twosComplement = true;
        String result = "";
        for (String row : rows) {
            belowRule |= RULE.matcher(row).find();
            String compact = SPACING.matcher(RULE.matcher(row).replaceAll("")).replaceAll("").replace('−', '-');
            var encoded = ENCODED.matcher(compact);
            var bits = BITS.matcher(compact);
            if (signed && !belowRule && encoded.matches()) {
                String digits = encoded.group(2);
                long decimal = Long.parseLong(encoded.group(1));
                long value = Long.parseLong(digits, 2);
                long modulus = 1L << digits.length();
                if (decimal < -modulus / 2 || decimal >= modulus / 2)
                    return "有符号数的位数不足，请逐位检查符号位和数值位";
                if (value != Math.floorMod(decimal, modulus)) {
                    // A sign bit alone doesn't distinguish sign-magnitude, ones' and two's complement.
                    if (body.contains("补码") || decimal >= 0
                            || value != modulus / 2 - decimal && value != modulus - 1 + decimal)
                        return "十进制标注与二进制编码不符，请检查符号位和每个数字";
                    twosComplement = false;
                }
                operands.add(digits);
            } else if (bits.matches()) {
                if (belowRule) {
                    if (!result.isEmpty()) return ""; // A multi-step calculation needs visual review.
                    result = bits.group(2);
                    addition |= bits.group(1) != null;
                } else {
                    operands.add(bits.group(2));
                    addition |= "+".equals(bits.group(1));
                }
            }
        }
        if (operands.size() != 2 || result.isEmpty()) return "";
        if (signed && (result.length() != operands.get(0).length() || result.length() != operands.get(1).length()))
            return "有符号竖式各行的二进制位数不一致，请核对缺失数字与符号位";
        if (addition && twosComplement) {
            long sum = Long.parseLong(operands.get(0), 2) + Long.parseLong(operands.get(1), 2);
            if (signed) sum %= 1L << result.length();
            if (sum != Long.parseLong(result, 2)) return "二进制加法的数位或进位可能有误，请对照原图逐位转写，勿自行改算";
        }
        return "";
    }
}
