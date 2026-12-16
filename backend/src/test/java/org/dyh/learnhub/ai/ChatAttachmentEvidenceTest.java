package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.dyh.learnhub.dto.AiChatAttachment;
import org.dyh.learnhub.dto.AiChatRequest;
import org.dyh.learnhub.entity.AgentEvent;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatAttachmentEvidenceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void validatesAttachmentsAndAcceptsAFileWithoutAdditionalTyping() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var req = new AiChatRequest();
            assertFalse(validator.validate(req).isEmpty());
            var file = new AiChatAttachment("示例.txt", "file", "合成文本", false, "document");
            req.setAttachments(List.of(file));
            assertTrue(validator.validate(req).isEmpty());
            assertEquals("请分析所附图片或文件。", req.getMessage());
            req.setAttachments(Collections.nCopies(5, file));
            assertFalse(validator.validate(req).isEmpty());
            req.setAttachments(List.of(new AiChatAttachment("", "other", "x".repeat(12_001), true, "unknown")));
            assertFalse(validator.validate(req).isEmpty());
        }
    }

    @Test void followupsSeeRecentAttachmentTextAndOlderOmissionsAreMarked() throws Exception {
        var file = new AiChatAttachment("合成图.png", "image", "甲".repeat(12_000), false, "ocr");
        var prior = new AgentEvent();
        prior.setRole("user");
        prior.setAttachmentsJson(json.writeValueAsString(List.of(file)));
        var followup = new ChatAttachmentEvidence(json, List.of(), List.of(prior));
        assertTrue(followup.prior(0).contains(file.text()));
        var fullTurn = new ChatAttachmentEvidence(json, Collections.nCopies(4, file), List.of(prior));
        var older = json.readTree(fullTurn.prior(0).substring(ChatAttachmentEvidence.HISTORY.length())).get(0);
        assertTrue(older.get("truncated").asBoolean());
        assertTrue(older.get("text").asText().isEmpty());
        assertEquals(4, json.readTree(fullTurn.current.substring(ChatAttachmentEvidence.CURRENT.length())).size());
    }
}
