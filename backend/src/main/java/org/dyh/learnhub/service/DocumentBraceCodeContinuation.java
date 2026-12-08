package org.dyh.learnhub.service;

import org.dyh.learnhub.service.DocumentIngestionService.Block;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** An unfinished lexical scope must actually cross each source boundary and close in the last part. */
final class DocumentBraceCodeContinuation {
    private static final Set<String> LANGUAGES = Set.of("", "c", "cpp", "c++", "java", "js", "javascript", "ts", "typescript",
            "csharp", "cs", "rust", "go");
    private static final Pattern CODE_SIGNAL = Pattern.compile(
            "(?m)^\\h*(?:#\\h*(?:include|define)|(?:int|void|char|float|double|struct|class|unsigned|long|static|const|if|while|for|switch|function|fn|func|let)\\b)");
    private static final Pattern FILE_START = Pattern.compile(
            "(?im)^\\h*(?://\\h*(?:file\\h*:\\h*)?[\\w./-]+\\.(?:c|h|cpp|hpp|js|ts|java|rs|go)\\b|#\\h*include\\b|package\\h+\\w|import\\h+\\w)");
    private static final Pattern FUNCTION_HEADER = Pattern.compile(
            "(?m)^\\h*(?:(?:static|inline|extern|const|unsigned|signed|long|short)\\h+)*(?:void|int|char|float|double|bool|long|short|size_t)"
                    + "[\\h*]+\\w+\\h*\\([^()\\n;{}]*\\)\\h*(?:\\{|$)");

    private DocumentBraceCodeContinuation() { }

    static boolean matches(List<Block> parts, String language) {
        if (!LANGUAGES.contains(language)) return false;
        String first = parts.getFirst().cleanText();
        if (language.isEmpty() && !CODE_SIGNAL.matcher(first).find()) return false;
        var state = new LexicalState();
        for (int i = 0; i < parts.size(); i++) {
            String code = parts.get(i).cleanText();
            if (code.length() > 60_000 || code.contains("\\begin{") || code.contains("\\end{")) return false;
            if (i > 0 && !state.blockComment && isNewListing(code)) return false;
            if (!state.read(code)) return false;
            if (i + 1 < parts.size() && state.closers.isEmpty()) {
                String last = code.stripTrailing();
                int line = last.lastIndexOf('\n') + 1;
                if (!FUNCTION_HEADER.matcher(last.substring(line)).matches()
                        || !parts.get(i + 1).cleanText().stripLeading().startsWith("{")) return false;
            }
        }
        return state.closers.isEmpty() && !state.blockComment;
    }

    private static boolean isNewListing(String code) {
        String head = code.stripLeading();
        // After an inherited closing brace, a new declaration in the same screenshot is legitimate.
        if (head.startsWith("}")) return false;
        var file = FILE_START.matcher(head);
        if (file.lookingAt()) return true;
        for (String line : head.split("\n", -1)) {
            String first = line.strip();
            if (!first.isEmpty() && !first.startsWith("//")) return FUNCTION_HEADER.matcher(first).lookingAt()
                    || FILE_START.matcher(first).lookingAt();
        }
        return false;
    }

    private static final class LexicalState {
        final Deque<Character> closers = new ArrayDeque<>();
        boolean blockComment;

        boolean read(String code) {
            char quote = 0;
            for (int i = 0; i < code.length(); i++) {
                char c = code.charAt(i);
                char next = i + 1 < code.length() ? code.charAt(i + 1) : 0;
                if (blockComment) {
                    if (c == '*' && next == '/') { blockComment = false; i++; }
                } else if (quote != 0) {
                    if (c == '\\') i++;
                    else if (c == quote) quote = 0;
                    else if (c == '\n') return false;
                } else if (c == '/' && next == '/') {
                    i = code.indexOf('\n', i + 2);
                    if (i < 0) break;
                } else if (c == '/' && next == '*') {
                    blockComment = true;
                    i++;
                } else {
                    switch (c) {
                        case '\'', '"' -> quote = c;
                        case '(' -> closers.push(')');
                        case '[' -> closers.push(']');
                        case '{' -> closers.push('}');
                        case ')', ']', '}' -> { if (closers.isEmpty() || closers.pop() != c) return false; }
                        default -> { }
                    }
                }
            }
            return quote == 0;
        }
    }
}
