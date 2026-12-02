package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.ai.DeepSeekClient;
import org.dyh.learnhub.ai.ModelRouting;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GroundingBatchVerificationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DeepSeekClient client = mock(DeepSeekClient.class);
    private final ModelRouting routing = mock(ModelRouting.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final GroundingService service = new GroundingService(client, routing, json, settings);
    private final List<String> modelInputs = new ArrayList<>();

    @BeforeEach
    void enableVerifier() {
        when(settings.effective(GroundingService.SETTING_GROUNDING)).thenReturn("1");
        when(routing.forTask(ModelRouting.TASK_GROUNDING)).thenReturn(
                new ModelRouting.ModelTarget("test", "test", "http://test.invalid", "", "test", true));
    }

    @Test
    void oversizedEvidenceUsesAllBatchesAndCanFindSupportInTheTail() throws Exception {
        String answer = "合成样本的末尾记录了约定。";
        String first = "证".repeat(RetrievalContextService.TOTAL_CHARS);
        String tail = "约定只写在合成样本的最末尾。";
        script(
                response("{\"claims\":[\"" + answer + "\"]}", "stop"),
                response("{\"verdicts\":[\"absent\"]}", "stop"),
                response("{\"verdicts\":[\"supported\"]}", "stop"));

        GroundingService.Result result = service.check("约定在哪里？", first + tail, answer);

        assertTrue(result.checked());
        assertTrue(result.grounded());
        assertTrue(result.unsupported().isEmpty());
        assertEquals(first.length() + tail.length(), result.evidenceChars());
        assertEquals(3, modelInputs.size());
        assertTrue(modelInputs.get(0).contains(answer), "extract claims from the full answer");
        assertTrue(modelInputs.get(1).contains(first));
        assertFalse(modelInputs.get(1).contains(tail), "the oversized material must arrive in separate requests");
        assertTrue(modelInputs.get(2).contains(tail));
    }

    @Test
    void mergesSupportAcrossBatchesAndKeepsMissingAndConflictingClaims() throws Exception {
        String answeredFirst = "合成流程先登记。";
        String answeredLater = "合成流程随后归档。";
        String missing = "合成流程允许省略检查。";
        String conflict = "合成表单甲采用绿色。";
        String answer = answeredFirst + answeredLater + missing + conflict;
        String first = "合成流程先登记。合成表单甲采用绿色。";
        String second = "登记后归档。补充记录写明合成表单甲采用蓝色。";
        script(
                response(json.writeValueAsString(Map.of("claims", List.of(answeredFirst, answeredLater, missing, conflict))), "stop"),
                response("{\"verdicts\":[\"supported\",\"absent\",\"absent\",\"supported\"]}", "stop"),
                response("{\"verdicts\":[\"absent\",\"supported\",\"absent\",\"contradicted\"]}", "stop"));

        GroundingService.Result result = service.checkBatches("合成流程是什么？", List.of(first, second), answer,
                Duration.ofSeconds(60), (ignored, total) -> {});

        assertTrue(result.checked());
        assertFalse(result.grounded());
        assertEquals(2, result.unsupported().size());
        assertTrue(result.unsupported().stream().anyMatch(item -> item.contains(missing)));
        assertTrue(result.unsupported().stream().anyMatch(item -> item.contains(conflict)));
        assertEquals(first.length() + second.length(), result.evidenceChars());
        assertTrue(modelInputs.get(1).contains(first));
        assertTrue(modelInputs.get(2).contains(second));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void jointlyChecksExactEvidenceFromSeparateBatches(boolean combinedCheckSucceeds) throws Exception {
        String answer = "合成项目由蓝组在五月启动。";
        String firstQuote = "合成项目的负责小组为蓝组。";
        String secondQuote = "合成项目的启动月份为五月。";
        String first = "第一批合成原文。" + firstQuote;
        String second = "最后一批合成原文。" + secondQuote;
        script(
                response(json.writeValueAsString(Map.of("claims", List.of(answer))), "stop"),
                response(json.writeValueAsString(Map.of("verdicts", List.of("absent"), "partialEvidence", List.of(firstQuote))), "stop"),
                response(json.writeValueAsString(Map.of("verdicts", List.of("absent"), "partialEvidence", List.of(secondQuote))), "stop"),
                response("{\"verdicts\":[\"supported\"]}", combinedCheckSucceeds ? "stop" : "length"));

        GroundingService.Result result = service.checkBatches("哪个小组在何时启动项目？", List.of(first, second),
                answer, Duration.ofSeconds(60), (ignored, total) -> { });

        assertEquals(combinedCheckSucceeds, result.checked());
        assertTrue(result.unsupported().isEmpty());
        assertEquals(first.length() + second.length(), result.evidenceChars());
        assertEquals(4, modelInputs.size());
        assertTrue(modelInputs.get(3).contains(firstQuote));
        assertTrue(modelInputs.get(3).contains(secondQuote));
        if (!combinedCheckSucceeds) assertTrue(result.note().contains("跨批依据未完成汇总"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"malformed", "missing", "truncated"})
    void failedBatchStillChecksLaterMaterialButCannotMarkAnswerVerified(String failure) throws Exception {
        String answer = "合成记录中列有甲项。";
        String first = "第一段合成材料。";
        String failed = "第二段合成材料。";
        String tail = "第三段合成材料说明甲项。";
        DeepSeekClient.ChatResult badBatch = switch (failure) {
            case "malformed" -> response("{\"verdicts\":[\"unknown\"]}", "stop");
            case "missing" -> response("{\"verdicts\":[]}", "stop");
            case "truncated" -> response("{\"verdicts\":[\"supported\"]}", "length");
            default -> throw new AssertionError(failure);
        };
        script(
                response("{\"claims\":[\"" + answer + "\"]}", "stop"),
                response("{\"verdicts\":[\"absent\"]}", "stop"),
                badBatch,
                response("{\"verdicts\":[\"supported\"]}", "stop"));

        GroundingService.Result result = service.checkBatches("有哪些项？", List.of(first, failed, tail), answer,
                Duration.ofSeconds(60), (ignored, total) -> {});

        assertFalse(result.checked());
        assertTrue(result.unsupported().isEmpty());
        assertEquals(first.length() + tail.length(), result.evidenceChars());
        assertTrue(result.note().contains("2"));
        assertTrue(result.note().contains("3"));
        assertEquals(4, modelInputs.size());
        assertTrue(modelInputs.get(3).contains(tail));
    }

    @Test
    void rejectsClaimsNotPresentInTheAnswerBeforeCheckingAnyBatch() throws Exception {
        script(response("{\"claims\":[\"凭空生成的句子。\"]}", "stop"));

        GroundingService.Result result = service.checkBatches("有哪些项？", List.of("甲项材料", "乙项材料"),
                "合成记录中列有甲项。", Duration.ofSeconds(60), (ignored, total) -> {});

        assertFalse(result.checked());
        assertEquals(0, result.evidenceChars());
        assertEquals(1, modelInputs.size());
    }

    private DeepSeekClient.ChatResult response(String content, String finishReason) {
        return new DeepSeekClient.ChatResult(json.createObjectNode().put("content", content), finishReason, 0, 0, 0);
    }

    private void script(DeepSeekClient.ChatResult... results) throws Exception {
        when(client.chatFull(anyList(), isNull(), anyString(), anyString(), anyString(), anyInt(), anyDouble(),
                anyString(), isNull(), any(Duration.class))).thenAnswer(invocation -> {
            List<Map<String, String>> messages = invocation.getArgument(0);
            int call = modelInputs.size();
            modelInputs.add(String.join("\n", messages.stream().map(message -> message.get("content")).toList()));
            assertTrue(call < results.length, "unexpected verification request " + (call + 1));
            return results[call];
        });
    }
}
