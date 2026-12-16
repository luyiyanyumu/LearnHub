package org.dyh.learnhub.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.util.regex.Pattern;

/** Optional response format for delivering Markdown and its suggested actions in a single model turn. */
public record AgentReplyEnvelope(String reply, JsonNode replyActions) {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();
    private static final Pattern OPEN_FENCE = Pattern.compile("^(`{3,}|~{3,})[ \\t]*(?:json|markdown)?$", Pattern.CASE_INSENSITIVE);

    /** Returns null for ordinary Markdown, code examples and incomplete responses. */
    public static AgentReplyEnvelope parse(String raw) {
        if (raw == null || raw.length() > 500_000) return null;
        String candidate = raw.strip();
        if (candidate.startsWith("```") || candidate.startsWith("~~~")) {
            int firstBreak = candidate.indexOf('\n');
            int lastBreak = candidate.lastIndexOf('\n');
            if (firstBreak < 0 || lastBreak <= firstBreak) return null;
            var opening = OPEN_FENCE.matcher(candidate.substring(0, firstBreak).stripTrailing());
            if (!opening.matches()) return null;
            String fence = opening.group(1);
            String closing = candidate.substring(lastBreak + 1).strip();
            if (closing.length() < fence.length() || !closing.chars().allMatch(c -> c == fence.charAt(0))) return null;
            // Backticks inside the JSON reply string belong to the Markdown the user will read.
            candidate = candidate.substring(firstBreak + 1, lastBreak).strip();
        }
        if (!candidate.startsWith("{") || !candidate.endsWith("}")) return null;
        try {
            JsonNode node = JSON.readTree(candidate);
            if (!node.isObject() || node.size() != 2 || !node.path("reply").isTextual()
                    || !node.path("replyActions").isArray()) return null;
            return new AgentReplyEnvelope(node.get("reply").textValue(), node.get("replyActions"));
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }
}
