package org.dyh.learnhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Map;

/** The bounded text produced from a file explicitly included in a chat turn. */
public record AiChatAttachment(
        @NotBlank @Size(max = 180) String name,
        @NotBlank @Pattern(regexp = "file|image") String kind,
        @NotBlank @Size(max = 12_000) String text,
        boolean truncated,
        @NotBlank @Pattern(regexp = "document|ocr|vision") String method) {
    public Map<String, Object> metadata() {
        return Map.of("name", name, "kind", kind, "method", method, "truncated", truncated);
    }
}
