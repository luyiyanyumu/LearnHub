package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.config.AiProperties;
import org.dyh.learnhub.service.ModelProfileService;
import org.dyh.learnhub.service.ModelUsageService;
import org.dyh.learnhub.service.SettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** All timing, transport, and model responses are synthetic; no network requests are sent. */
class ClientRetryBudgetTest {
    private static final String RESTARTABLE = "{\"error\":{\"message\":"
            + "\"the engine stopped unexpectedly; the next request restarts it\"}}";
    private static final String SUCCESS = "{\"choices\":[{\"message\":{\"role\":\"assistant\","
            + "\"content\":\"synthetic answer\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":4}}";

    private HttpClient http;
    private DeepSeekClient client;
    private ModelUsageService usage;
    private AtomicLong now;

    @BeforeEach
    void setup() {
        http = mock(HttpClient.class);
        usage = mock(ModelUsageService.class);
        now = new AtomicLong();
        client = new DeepSeekClient(new AiProperties(), mock(SettingsService.class), new ObjectMapper(),
                mock(ModelProfileService.class), mock(ModelRouting.class));
        ReflectionTestUtils.setField(client, "http", http);
        ReflectionTestUtils.setField(client, "modelUsage", usage);
        ReflectionTestUtils.setField(client, "nanoTime", (LongSupplier) now::get);
    }

    @Test
    void engineRecoveryOnlyUsesRemainingTimeAndPreservesTheRequest() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> {
                    requests.add(invocation.getArgument(0));
                    if (requests.size() == 1) {
                        now.addAndGet(Duration.ofMillis(400).toNanos());
                        return response(503, RESTARTABLE);
                    }
                    return response(200, SUCCESS);
                });

        DeepSeekClient.ChatResult result;
        try (var ignored = ModelUsageContext.open("阅读器翻译", "合成配置")) {
            result = call(Duration.ofSeconds(1));
        }

        assertEquals("synthetic answer", result.message().path("content").asText());
        assertEquals(12, result.promptTokens());
        assertEquals(2, requests.size());
        HttpRequest first = requests.get(0);
        HttpRequest retry = requests.get(1);
        assertEquals(Duration.ofSeconds(1), first.timeout().orElseThrow());
        assertEquals(Duration.ofMillis(600), retry.timeout().orElseThrow());
        assertEquals(URI.create("http://synthetic.invalid/v1/chat/completions"), retry.uri());
        assertEquals(first.method(), retry.method());
        assertEquals(first.headers(), retry.headers());
        assertSame(first.bodyPublisher().orElseThrow(), retry.bodyPublisher().orElseThrow());
        verify(usage).record("阅读器翻译", "合成配置", "synthetic-model", 12L, 4L, null);
        verifyNoMoreInteractions(usage);
    }

    @ParameterizedTest
    @ValueSource(longs = {1000, 1001})
    void exhaustedBudgetDoesNotSendARecoveryRequest(long elapsedMillis) throws Exception {
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> {
                    now.set(Duration.ofMillis(elapsedMillis).toNanos());
                    return response(503, RESTARTABLE);
                });

        assertThrows(HttpTimeoutException.class, () -> call(Duration.ofSeconds(1)));

        verify(http, times(1)).send(any(HttpRequest.class),
                org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    void requestPreparationSharesTheOriginalBudget() throws Exception {
        LongSupplier clock = mock(LongSupplier.class);
        when(clock.getAsLong()).thenReturn(0L, Duration.ofSeconds(1).toNanos());
        ReflectionTestUtils.setField(client, "nanoTime", clock);

        assertThrows(HttpTimeoutException.class, () -> call(Duration.ofSeconds(1)));

        verifyNoInteractions(http, usage);
    }

    @Test
    void aSecondEngineCrashDoesNotCreateAnUnboundedRetryLoop() throws Exception {
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> {
                    now.addAndGet(Duration.ofMillis(200).toNanos());
                    return response(503, RESTARTABLE);
                });

        assertThrows(RuntimeException.class, () -> call(Duration.ofSeconds(1)));

        verify(http, times(2)).send(any(HttpRequest.class),
                org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    void ordinaryServiceErrorsDoNotConsumeASecondAttempt() throws Exception {
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> response(503, "{\"error\":{\"message\":\"temporarily unavailable\"}}"));

        assertThrows(RuntimeException.class, () -> call(Duration.ofSeconds(1)));

        verify(http, times(1)).send(any(HttpRequest.class),
                org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aStreamingRejectionReportsTheStatusWithoutReadingTheProviderBody() throws Exception {
        AtomicBoolean read = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        Stream<String> body = Stream.generate(() -> {
            read.set(true);
            return "synthetic-private-response";
        }).limit(1).onClose(() -> closed.set(true));
        HttpResponse<Stream<String>> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(401);
        when(response.body()).thenReturn(body);
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<Stream<String>>>any()))
                .thenReturn(response);

        var failure = assertThrows(DeepSeekClient.StreamingHttpException.class, () -> client.chatStream(
                List.of(Map.of("role", "user", "content", "synthetic question")),
                "http://synthetic.invalid/v1", "synthetic-test-key", "synthetic-model", 64, 0.2,
                "disabled", null, Duration.ofSeconds(1), null));

        assertEquals(401, failure.statusCode());
        assertTrue(failure.getMessage().contains("HTTP 401"));
        assertFalse(read.get());
        assertTrue(closed.get());
        verify(usage).record("模型调用", null, "synthetic-model", null, null, null);
    }

    @Test
    void streamingUsesFinalUsageOnceAndStillPublishesAllTextChunks() throws Exception {
        Stream<String> body = Stream.of(
                "data: {\"choices\":[{\"delta\":{\"content\":\"AB\"}}],\"usage\":null}",
                "data: {\"choices\":[{\"delta\":{\"content\":\"C\"}}]}",
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":23,\"completion_tokens\":5,\"total_tokens\":28}}",
                "data: [DONE]");
        mockStream(body);
        List<Integer> progress = new ArrayList<>();
        try (var ignored = ModelUsageContext.open("生成主题 Wiki", "合成档案")) {
            assertEquals("ABC", client.chatStream(List.of(Map.of("role", "user", "content", "synthetic")),
                    "http://synthetic.invalid/v1", "synthetic-test-key", "synthetic-model", 64, 0.2,
                    "disabled", null, Duration.ofSeconds(1), progress::add));
        }

        assertEquals(List.of(2, 3), progress);
        verify(usage).record("生成主题 Wiki", "合成档案", "synthetic-model", 23L, 5L, 28L);
        verifyNoMoreInteractions(usage);
    }

    @Test
    void officialChatPricesTheReportedCacheSplitOnceAfterTransientRecovery() throws Exception {
        long created = Instant.parse("2026-12-07T01:00:00Z").getEpochSecond();
        String success = SUCCESS.replace("{\"choices\"", "{\"created\":" + created + ",\"choices\"")
                .replace("\"prompt_tokens\":12", "\"prompt_tokens\":12,\"prompt_cache_hit_tokens\":4,\"prompt_cache_miss_tokens\":8");
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> response(503, RESTARTABLE)).thenAnswer(invocation -> response(200, success));

        client.chatFull(List.of(Map.of("role", "user", "content", "synthetic question")), null,
                "https://api.deepseek.com/v1", "synthetic-test-key", "deepseek-flash", 64, 0.2,
                "disabled", null, Duration.ofSeconds(1));

        verify(usage).record("模型调用", null, "deepseek-flash", 12L, 4L, null, true, new BigDecimal("0.00004816"));
        verifyNoMoreInteractions(usage);
    }

    @Test
    void officialStreamingRetainsTheProviderTimestampForTheFinalUsageFrame() throws Exception {
        long sunday = Instant.parse("2026-12-06T08:00:00Z").getEpochSecond();
        mockStream(Stream.of("data: {\"created\":" + sunday + ",\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}",
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":23,\"completion_tokens\":5,\"total_tokens\":28,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":3}}}", "data: [DONE]"));

        assertEquals("ok", client.chatStream(List.of(Map.of("role", "user", "content", "synthetic")),
                "https://api.deepseek.com", "synthetic-test-key", "deepseek-flash", 64, 0.2,
                "disabled", null, Duration.ofSeconds(1), null));

        verify(usage).record("模型调用", null, "deepseek-flash", 23L, 5L, 28L, true, new BigDecimal("0.00004006"));
        verifyNoMoreInteractions(usage);
    }

    @Test
    void thirdPartyWithTheSameModelNameKeepsTokenCountsWithoutOfficialPricing() throws Exception {
        String success = SUCCESS.replace("\"prompt_tokens\":12", "\"prompt_tokens\":12,\"prompt_cache_hit_tokens\":4");
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> response(200, success));

        client.chatFull(List.of(Map.of("role", "user", "content", "synthetic question")), null,
                "https://api.deepseek.com.synthetic.invalid/v1", "synthetic-test-key", "deepseek-flash", 64, 0.2,
                "disabled", null, Duration.ofSeconds(1));

        verify(usage).record("模型调用", null, "deepseek-flash", 12L, 4L, null);
        verifyNoMoreInteractions(usage);
    }

    @Test
    void streamedTextWithoutUsageRemainsCountedWithUnknownTokens() throws Exception {
        mockStream(Stream.of("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}", "data: [DONE]"));

        assertEquals("ok", client.chatStream(List.of(Map.of("role", "user", "content", "synthetic")),
                "http://synthetic.invalid/v1", "synthetic-test-key", "synthetic-model", 64, 0.2,
                "disabled", null, Duration.ofSeconds(1), null));

        verify(usage).record("模型调用", null, "synthetic-model", null, null, null);
        verifyNoMoreInteractions(usage);
    }

    @Test
    void nestedOperationScopeRestoresTheParentWithoutReusingItsProfile() {
        try (var outer = ModelUsageContext.open("对话", "对话模型")) {
            try (var inner = ModelUsageContext.open("向量检索")) {
                assertEquals("向量检索", ModelUsageContext.currentOperation("备用操作"));
                assertNull(ModelUsageContext.currentProfile());
            }
            assertEquals("对话", ModelUsageContext.currentOperation("备用操作"));
            assertEquals("对话模型", ModelUsageContext.currentProfile());
        }
        assertEquals("备用操作", ModelUsageContext.currentOperation("备用操作"));
        assertNull(ModelUsageContext.currentProfile());
    }

    @SuppressWarnings("unchecked")
    private void mockStream(Stream<String> body) throws Exception {
        HttpResponse<Stream<String>> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<Stream<String>>>any()))
                .thenReturn(response);
    }

    private DeepSeekClient.ChatResult call(Duration timeout) throws Exception {
        return client.chatFull(List.of(Map.of("role", "user", "content", "synthetic question")), List.of(),
                "http://synthetic.invalid/v1", "synthetic-test-key", "synthetic-model",
                64, 0.2, "disabled", null, timeout);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(int status, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }
}
