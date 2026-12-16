package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.service.GroundingEvidence;
import org.dyh.learnhub.service.RetrievalContextService;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AgentEvidenceBudgetTest {
    @Test void batchesUseTheCapturedBudgetAndKeepWholeSourcesTogether() {
        String source = "合".repeat(9000);
        String editor = "补充当前编辑器原文";
        String extra = "新".repeat(4000);
        var context = new RetrievalContextService.Context(List.of(source), List.of(), List.of());
        var evidence = new AgentToolEvidence(context, new ObjectMapper(), 12000);
        assertNull(evidence.skipReason());
        assertEquals(List.of(source), evidence.batches());

        evidence.addSuppliedExcerpt(editor);
        evidence.addSuppliedExcerpt(extra);

        assertEquals(List.of(source + "\n\n" + editor, extra), evidence.batches());
        assertNull(evidence.skipReason());
    }

    @Test void largerIndividualSourcesAreSplitAtTheDefaultBudget() {
        String completeBatch = "合".repeat(7000);
        var context = new RetrievalContextService.Context(List.of(completeBatch + "尾"), List.of(), List.of());
        var evidence = new AgentToolEvidence(context, new ObjectMapper());

        assertEquals(List.of(completeBatch, "尾"), evidence.batches());
        assertNull(evidence.skipReason());
    }

    @Test void splittingPrefersParagraphEndsAndKeepsEveryCharacterInOrder() {
        String paragraph = "第一段内容。\n\n";
        String source = paragraph + "乙".repeat(11) + "🙂" + "下一段。";
        var chunks = GroundingEvidence.split(source, 12);

        assertEquals(paragraph, chunks.getFirst());
        assertEquals(source, String.join("", chunks));
        assertTrue(chunks.stream().allMatch(chunk -> !chunk.isEmpty() && chunk.length() <= 12
                && !Character.isLowSurrogate(chunk.charAt(0))
                && !Character.isHighSurrogate(chunk.charAt(chunk.length() - 1))));
    }
}
