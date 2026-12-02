package org.dyh.learnhub.service;

import java.util.ArrayList;
import java.util.List;

/** Splits verification material without omitting any of its text. */
public final class GroundingEvidence {
    private GroundingEvidence() { }

    public static List<String> split(String text, int limit) {
        if (limit <= 0) throw new IllegalArgumentException("证据预算须为正数");
        if (text == null || text.isEmpty()) return List.of();
        if (text.length() <= limit) return List.of(text);

        List<String> chunks = new ArrayList<>();
        for (int start = 0; start < text.length();) {
            int end = start + Math.min(limit, text.length() - start);
            if (end < text.length()) {
                end = boundary(text, start, end);
                if (end > start + 1 && crossesCharacter(text, end)) end--;
            }
            chunks.add(text.substring(start, end));
            start = end;
        }
        return List.copyOf(chunks);
    }

    private static int boundary(String text, int start, int limit) {
        int newline = -1;
        int sentence = -1;
        int space = -1;
        // Searching the last half favors readable ends without making very short batches.
        int earliest = start + Math.max(1, (limit - start) / 2);
        for (int end = limit; end >= earliest; end--) {
            char c = text.charAt(end - 1);
            if (c == '\n') {
                if (end > start + 1 && text.charAt(end - 2) == '\n') return end;
                if (newline < 0) newline = end;
            } else if (sentence < 0 && ("。！？；!?;".indexOf(c) >= 0
                    || c == '.' && Character.isWhitespace(text.charAt(end)))) {
                sentence = end;
            } else if (space < 0 && Character.isWhitespace(c)) {
                space = end;
            }
        }
        if (newline >= 0) return newline;
        if (sentence >= 0) return sentence;
        return space >= 0 ? space : limit;
    }

    private static boolean crossesCharacter(String text, int end) {
        char left = text.charAt(end - 1);
        char right = text.charAt(end);
        return (Character.isHighSurrogate(left) && Character.isLowSurrogate(right)) || (left == '\r' && right == '\n');
    }
}
