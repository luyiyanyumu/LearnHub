package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.ai.DeepSeekClient;
import org.dyh.learnhub.ai.ModelRouting;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpTimeoutException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentFormulaComparisonTest {
    private static final String VALID = """
            {"verdict":"matches","complete":true,"structure":true,"symbols":true,"indices":true,"numbering":true}
            """;
    private static final String KEY = "synthetic-secret";
    private static final String LATEX = "x+1=2";
    private static final String CLOUD = "https://vision.example.invalid/v1";

    private final ObjectMapper json = new ObjectMapper();
    private final DeepSeekClient client = mock(DeepSeekClient.class);
    private final ModelRouting routing = mock(ModelRouting.class);
    private final DocumentFormulaComparison service = new DocumentFormulaComparison(client, routing,
            new DocumentVisionClient(client, routing));
    private byte[] crop;

    @BeforeEach void setup() throws Exception {
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(24, 18, BufferedImage.TYPE_BYTE_GRAY), "png", output);
        crop = output.toByteArray();
        when(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION)).thenReturn(target(CLOUD + "/chat/completions", KEY, false));
    }

    @Test void comparesOnlyTheOriginalCropAndExistingLatexUsingThePinnedCloudProfile() throws Exception {
        var capabilities = service.capabilities();
        assertEquals(true, capabilities.get("available"));
        assertEquals("合成云端模型", capabilities.get("profile"));
        assertFalse(capabilities.toString().contains(KEY));
        assertFalse(capabilities.toString().contains(CLOUD));

        var pinned = service.pin();
        when(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION)).thenReturn(null);
        respond(VALID, "stop");
        assertEquals(DocumentFormulaComparison.Verdict.MATCHES, pinned.compare(crop, LATEX));
        assertThrows(IllegalStateException.class, service::pin);

        var messages = ArgumentCaptor.forClass(List.class);
        verify(client).chatFull(messages.capture(), isNull(), eq(CLOUD), eq(KEY), eq("synthetic-vision"),
                anyInt(), eq(0.0), eq("disabled"), isNull(), any());
        List<?> payload = messages.getValue();
        assertEquals(2, payload.size());
        var system = (Map<?, ?>) payload.getFirst();
        assertEquals("system", system.get("role"));
        String prompt = system.get("content").toString();
        assertTrue(prompt.contains("不可信资料"));
        assertTrue(prompt.contains("逐条比对上横线的左右端点、覆盖范围和嵌套层级"));
        assertTrue(prompt.contains("混淆时 structure=false，输出 different"));
        var user = (Map<?, ?>) payload.getLast();
        assertEquals("user", user.get("role"));
        var content = (List<?>) user.get("content");
        assertEquals(2, content.size());
        var text = (Map<?, ?>) content.getFirst();
        assertEquals(Map.of("candidateLaTeX", LATEX), json.readValue(text.get("text").toString(), Map.class));
        assertEquals("image_url", ((Map<?, ?>) content.getLast()).get("type"));
        verify(routing, never()).forTask(ModelRouting.TASK_CHAT);
    }

    @Test void keepsDisagreementsAndIncompletelyCheckedFormulaPending() throws Exception {
        var pinned = service.pin();
        respond(VALID.replace("\"matches\"", "\"different\"").replace("\"indices\":true", "\"indices\":false"), "stop");
        assertEquals(DocumentFormulaComparison.Verdict.DIFFERENT, pinned.compare(crop, LATEX));
        respond(VALID.replace("\"numbering\":true", "\"numbering\":false"), "stop");
        assertEquals(DocumentFormulaComparison.Verdict.UNCERTAIN, pinned.compare(crop, LATEX));
        respond(VALID.replace("\"matches\"", "\"uncertain\""), "stop");
        assertEquals(DocumentFormulaComparison.Verdict.UNCERTAIN, pinned.compare(crop, LATEX));
    }

    @Test void complexCloudDifferenceRereadsWithPinnedProfileAndReturnsOnlyARecheckedManualDraft() throws Exception {
        var pinned = service.pin();
        when(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION)).thenReturn(null);
        String original = "x_{1}+\\overline{ab}";
        String corrected = "x_{1}+a\\overline{b}";
        String reread = json.writeValueAsString(Map.of("blank", false, "uncertain", false, "blocks",
                List.of(Map.of("type", "formula", "rect", List.of(10, 20, 300, 450), "latex", corrected))));
        when(client.chatFull(anyList(), isNull(), eq(CLOUD), eq(KEY), eq("synthetic-vision"),
                anyInt(), anyDouble(), anyString(), isNull(), any())).thenReturn(
                reply(VALID.replace("\"matches\"", "\"different\"").replace("\"structure\":true", "\"structure\":false")),
                reply(reread), reply(VALID));
        var review = pinned.review(crop, original, () -> false);
        assertEquals(DocumentFormulaComparison.Verdict.DIFFERENT, review.verdict());
        assertEquals(new DocumentBlockRecognition.Preview(corrected, "formula", "vision"), review.correction());
        var messages = ArgumentCaptor.forClass(List.class);
        verify(client, times(3)).chatFull(messages.capture(), isNull(), eq(CLOUD), eq(KEY), eq("synthetic-vision"),
                anyInt(), anyDouble(), anyString(), isNull(), any());
        for (int i : List.of(0, 2)) {
            var user = (Map<?, ?>) messages.getAllValues().get(i).getLast();
            var content = (List<?>) user.get("content");
            assertEquals(3, content.size());
            assertTrue(content.get(1).toString().contains(Base64.getEncoder().encodeToString(crop)));
            assertTrue(content.get(2).toString().contains(Base64.getEncoder().encodeToString(
                    FormulaPreviewRenderer.render(List.of(i == 0 ? original : corrected)))));
        }
        assertTrue(messages.getAllValues().get(1).toString().contains("结构、横线范围和列对齐"));
        verify(routing, times(1)).forTask(ModelRouting.TASK_DOCUMENT_VISION);
    }

    @Test void uncertainComparisonOrStopBetweenCallsDoesNotReread() throws Exception {
        var pinned = service.pin();
        respond(VALID.replace("\"matches\"", "\"uncertain\""), "stop");
        assertEquals(new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.UNCERTAIN, null),
                pinned.review(crop, "x^3", () -> false));
        respond(VALID.replace("\"matches\"", "\"different\""), "stop");
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertNull(pinned.review(crop, "x^3", () -> checks.incrementAndGet() > 1).correction());
        verify(client, times(2)).chatFull(anyList(), isNull(), anyString(), any(), anyString(),
                anyInt(), anyDouble(), anyString(), isNull(), any());
    }

    private DeepSeekClient.ChatResult reply(String text) {
        return new DeepSeekClient.ChatResult(json.createObjectNode().put("content", text), "stop", 0, 0, 0);
    }

    @Test void rejectsMalformedDecisionsAndNonfinalReplies() throws Exception {
        var pinned = service.pin();
        for (String malformed : List.of(
                VALID.replace("\"matches\"", "\"probably\""),
                VALID.replace("\"complete\":true", "\"complete\":\"true\""),
                VALID.replace("\"verdict\":", "\"verdict\":\"uncertain\",\"verdict\":"),
                VALID + " {}",
                "{\"verdict\":\"matches\"}")) {
            respond(malformed, "stop");
            assertThrows(IllegalStateException.class, () -> pinned.compare(crop, LATEX));
        }
        respond(VALID, "length");
        assertThrows(IllegalStateException.class, () -> pinned.compare(crop, LATEX));
        var refusal = json.createObjectNode().put("content", VALID).put("refusal", "synthetic refusal");
        when(client.chatFull(anyList(), isNull(), eq(CLOUD), eq(KEY), anyString(), anyInt(), anyDouble(), anyString(), isNull(), any()))
                .thenReturn(new DeepSeekClient.ChatResult(refusal, "stop", 0, 0, 0));
        assertThrows(IllegalStateException.class, () -> pinned.compare(crop, LATEX));
    }

    @Test void invalidCropsAndUnusableLatexNeverReachTheProvider() {
        var pinned = service.pin();
        assertThrows(IllegalStateException.class, () -> pinned.compare(new byte[]{1}, LATEX));
        for (String invalid : List.of("", "x_{", "\\text{?}", "\\input{unknown}")) {
            assertEquals(DocumentFormulaComparison.Verdict.UNCERTAIN, pinned.compare(crop, invalid));
        }
        verifyNoInteractions(client);
    }

    @Test void rejectsUnassignedLocalInsecureOrUnauthenticatedProfiles() {
        for (var target : List.of(
                target("https://127.0.0.2/v1", KEY, false),
                target("http://vision.example.invalid/v1", KEY, false),
                target("https://ollama.example.invalid/v1", KEY, true),
                target("https://[::1]/v1", KEY, false),
                target("https://10.0.0.2/v1", KEY, false),
                target(CLOUD, "", false))) {
            when(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION)).thenReturn(target);
            assertEquals(false, service.capabilities().get("available"));
            assertThrows(IllegalStateException.class, service::pin);
        }
        when(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION)).thenReturn(null);
        assertEquals(false, service.capabilities().get("available"));
        assertThrows(IllegalStateException.class, service::pin);
        verifyNoInteractions(client);
    }

    @Test void reportsTimeoutsAndProviderFailuresWithoutTheirContent() throws Exception {
        var pinned = service.pin();
        when(client.chatFull(anyList(), isNull(), eq(CLOUD), eq(KEY), anyString(), anyInt(), anyDouble(), anyString(), isNull(), any()))
                .thenThrow(new HttpTimeoutException(KEY), new IllegalStateException(KEY));
        var timeout = assertThrows(IllegalStateException.class, () -> pinned.compare(crop, LATEX));
        assertTrue(timeout.getMessage().contains("超时"));
        assertFalse(timeout.getMessage().contains(KEY));
        var failure = assertThrows(IllegalStateException.class, () -> pinned.compare(crop, LATEX));
        assertFalse(failure.getMessage().contains(KEY));
        assertNull(failure.getCause());
    }

    private void respond(String decision, String finish) throws Exception {
        when(client.chatFull(anyList(), isNull(), eq(CLOUD), eq(KEY), anyString(), anyInt(), anyDouble(), anyString(), isNull(), any()))
                .thenReturn(new DeepSeekClient.ChatResult(json.createObjectNode().put("content", decision), finish, 0, 0, 0));
    }

    private static ModelRouting.ModelTarget target(String base, String key, boolean local) {
        return new ModelRouting.ModelTarget("synthetic-cloud", "合成云端模型", base, key, "synthetic-vision", local);
    }
}
