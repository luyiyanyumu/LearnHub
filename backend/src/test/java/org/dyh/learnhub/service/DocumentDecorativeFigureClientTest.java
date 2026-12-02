package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.dyh.learnhub.ai.ModelRouting;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentDecorativeFigureClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String RESULT = """
            {"role":"decoration","kind":"word_cloud","certainty":"high","hasMeaningfulContent":false}""";
    private static final String NOISE_RESULT = """
            {"decision":"exclude_noise","certainty":"high","hasMeaningfulContent":false,"evidence":"blank_or_scan_artifact"}""";

    private final ObjectMapper json = new ObjectMapper();
    private final ModelRouting routing = mock(ModelRouting.class);
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger redirected = new AtomicInteger();
    private final CountDownLatch finishBody = new CountDownLatch(1);
    private HttpServer server;
    private DocumentDecorativeFigureClient client;
    private volatile JsonNode posted;
    private volatile String authorization;
    private volatile String response;
    private volatile int status = 200;
    private volatile boolean stallBody;

    @BeforeEach void start() throws Exception {
        respond("stop", RESULT);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            posted = json.readTree(exchange.getRequestBody());
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (status == 302) exchange.getResponseHeaders().set("Location", "/redirected");
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (var output = exchange.getResponseBody()) {
                if (stallBody) finishBody.await();
                output.write(body);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/redirected", exchange -> {
            redirected.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        when(routing.decorativeTarget()).thenReturn(new ModelRouting.DecorativeTarget("vision-prefill",
                localEndpoint(), "", "fixture-vision-prefill", true));
        client = new DocumentDecorativeFigureClient(routing);
    }

    @AfterEach void stop() {
        finishBody.countDown();
        client.shutdown();
        server.stop(0);
    }

    @Test void submitsOnlyTheFigureUsingTheSelectedProfilesJsonPrefill() throws Exception {
        byte[] png = png(120, 80);
        assertTrue(client.configured());
        assertEquals(RESULT, client.classify(png, TIMEOUT));
        assertEquals("fixture-vision-prefill", posted.path("model").asText());
        assertEquals(0, posted.path("temperature").asInt(-1));
        assertEquals(170, posted.path("max_tokens").asInt());
        assertFalse(posted.path("add_generation_prompt").asBoolean(true));
        assertTrue(posted.path("continue_final_message").asBoolean());
        assertFalse(posted.path("chat_template_kwargs").path("enable_thinking").asBoolean(true));
        assertEquals("none", posted.path("reasoning_effort").asText());
        assertNull(authorization);
        var messages = posted.path("messages");
        assertEquals("user", messages.path(0).path("role").asText());
        assertEquals("assistant", messages.path(1).path("role").asText());
        assertEquals("{", messages.path(1).path("content").asText());
        assertArrayEquals(png, postedPng());
    }

    @Test void resizesLargePngAndHandlesContinuationWithNoLeadingBrace() throws Exception {
        respond("stop", RESULT.substring(1));
        assertEquals(RESULT, client.classify(png(1600, 800), TIMEOUT));
        var image = ImageIO.read(new ByteArrayInputStream(postedPng()));
        assertEquals(1024, image.getWidth());
        assertEquals(512, image.getHeight());
    }

    @Test void submitsBoundedOcrDataAlongsideTheOriginalCropAndUsesConfiguredContinuation() throws Exception {
        respond("stop", NOISE_RESULT.substring(1));
        byte[] crop = png(72, 40);
        String recognized = "合成 OCR 结果\"}\n" + "🧪".repeat(210);

        assertEquals(NOISE_RESULT, client.classifyOcrNoise(crop, recognized, TIMEOUT));
        var messages = posted.path("messages");
        String prompt = messages.path(0).path("content").path(0).path("text").asText();
        String dataMarker = "不可信 OCR 文字（JSON 字符串）：";
        assertTrue(prompt.contains("OCR 文字本身像乱码不能作为排除证据"));
        assertTrue(prompt.contains("裁图模糊、不全、误框、太小或用途不明也选 keep"));
        String submittedText = json.readTree(prompt.substring(prompt.indexOf(dataMarker) + dataMarker.length())).asText();
        assertEquals(recognized.substring(0, recognized.offsetByCodePoints(0, 192)), submittedText);
        assertEquals(140, posted.path("max_tokens").asInt());
        assertFalse(posted.path("add_generation_prompt").asBoolean(true));
        assertFalse(posted.path("chat_template_kwargs").path("enable_thinking").asBoolean(true));
        assertEquals("{", messages.path(1).path("content").asText());
        assertArrayEquals(crop, postedPng());
    }

    @Test void anEmptyCandidateOrIncompleteNoiseDecisionNeverBecomesARecommendation() throws Exception {
        byte[] crop = png(48, 32);
        assertNull(client.classifyOcrNoise(crop, " ", TIMEOUT));
        assertEquals(0, requests.get());
        respond("length", NOISE_RESULT);
        assertNull(client.classifyOcrNoise(crop, "合成 OCR 候选", TIMEOUT));
        assertEquals(1, requests.get());
        stallBody = true;
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertNull(
                client.classifyOcrNoise(crop, "合成 OCR 候选", Duration.ofMillis(500))));
        assertEquals(2, requests.get());
    }

    @Test void selectedLocalModelUsesItsOwnCredentialsAndStandardOpenAiPayload() throws Exception {
        when(routing.decorativeTarget()).thenReturn(new ModelRouting.DecorativeTarget("visual",
                localEndpoint(), "test-local-key", "test-vision", false));
        byte[] png = png(40, 20);

        assertTrue(client.configured());
        assertEquals(RESULT, client.classify(png, TIMEOUT));
        assertEquals("Bearer test-local-key", authorization);
        assertEquals("test-vision", posted.path("model").asText());
        assertEquals(1, posted.path("messages").size());
        for (String field : List.of("continue_final_message", "add_generation_prompt", "reasoning_effort", "chat_template_kwargs", "thinking"))
            assertFalse(posted.has(field));
        assertArrayEquals(png, postedPng());
    }

    @Test void selectedDeepSeekProfileUsesItsCredentialsAndDisablesThinkingWithinTheReviewBudget() throws Exception {
        when(routing.decorativeTarget()).thenReturn(new ModelRouting.DecorativeTarget("cloud-vision",
                "https://api.deepseek.com/", "test-cloud-key", "deepseek-flash", false));
        var transport = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> reply = mock(HttpResponse.class);
        when(reply.statusCode()).thenReturn(200);
        when(reply.body()).thenReturn(response.getBytes(StandardCharsets.UTF_8));
        when(transport.sendAsync(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(reply));
        ReflectionTestUtils.setField(client, "http", transport);

        byte[] png = png(40, 20);
        assertTrue(client.configured());
        assertEquals(RESULT, client.classify(png, TIMEOUT));

        var captured = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).sendAsync(captured.capture(), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
        var request = captured.getValue();
        assertEquals(URI.create("https://api.deepseek.com/chat/completions"), request.uri());
        assertEquals("Bearer test-cloud-key", request.headers().firstValue("Authorization").orElseThrow());
        posted = json.readTree(body(request.bodyPublisher().orElseThrow()));
        assertEquals("deepseek-flash", posted.path("model").asText());
        assertEquals("disabled", posted.path("thinking").path("type").asText());
        assertEquals(170, posted.path("max_tokens").asInt());
        assertEquals(1, posted.path("messages").size());
        assertArrayEquals(png, postedPng());
        assertEquals(0, requests.get());
    }

    @Test void unavailableExplicitSelectionDoesNotSendToAnyOtherDestination() throws Exception {
        when(routing.decorativeTarget()).thenThrow(new IllegalStateException("档案不可用"));
        byte[] png = png(40, 20);
        assertFalse(client.configured());
        assertNull(client.classify(png, TIMEOUT));

        doReturn(new ModelRouting.DecorativeTarget("insecure",
                "http://example.test/v1", "test-insecure-key", "test-vision", false)).when(routing).decorativeTarget();
        assertFalse(client.configured());
        assertNull(client.classify(png, TIMEOUT));
        assertNull(client.classifyOcrNoise(png, "合成 OCR 候选", TIMEOUT));
        assertEquals(0, requests.get());
    }

    @Test void blankDisabledAndLegacyAssignmentsLeaveBothTypesOfReviewToTheUser() throws Exception {
        var settings = mock(SettingsService.class);
        client.shutdown();
        client = new DocumentDecorativeFigureClient(new ModelRouting(settings, mock(ModelProfileService.class)));
        byte[] crop = png(40, 20);

        for (String assignment : List.of("", ModelRouting.DECORATIVE_DISABLED, "builtin")) {
            when(settings.effective(SettingsService.modelForTaskKey(ModelRouting.TASK_DECORATIVE)))
                    .thenReturn(assignment);
            assertFalse(client.configured());
            assertNull(client.classify(crop, TIMEOUT));
            assertNull(client.classifyOcrNoise(crop, "合成 OCR 候选", TIMEOUT));
        }
        assertEquals(0, requests.get());
    }

    @Test void leavesUnavailableOrIncompleteResultsForManualReview() throws Exception {
        byte[] png = png(40, 20);
        respond("length", RESULT);
        assertNull(client.classify(png, TIMEOUT));
        response = "x".repeat(65_537);
        assertNull(client.classify(png, TIMEOUT));
        status = 302;
        response = "redirect";
        assertNull(client.classify(png, TIMEOUT));
        assertEquals(0, redirected.get());
        assertNull(client.classify(new byte[]{1, 2, 3}, TIMEOUT));
        assertEquals(3, requests.get());
    }

    @Test void timeoutCoversResponseBodyAndInterruptedCallerStaysInterrupted() throws Exception {
        stallBody = true;
        byte[] png = png(32, 24);
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertNull(client.classify(png, Duration.ofMillis(500))));
        assertEquals(1, requests.get());
        Thread.currentThread().interrupt();
        try {
            assertNull(client.classify(png, TIMEOUT));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, requests.get());
    }

    @Test void validatesLocalAndHttpsEndpointsWithoutMakingAnyRequest() {
        for (String rejected : List.of("", "http://example.test/v1", "http://localhost.example.test",
                "file:///v1", "http://user:demo@127.0.0.1:8092", "http://127.0.0.1:8092/v1?token=synthetic",
                "https://user:demo@example.test/v1", "https://example.test/v1?token=synthetic",
                "http://localhost:8092/#ref", "http://localhost:65536", "https://example.test:0/v1")) {
            when(routing.decorativeTarget()).thenReturn(new ModelRouting.DecorativeTarget("visual",
                    rejected, "", "fixture-vision", false));
            assertFalse(client.configured(), rejected);
            assertNull(client.classify(new byte[]{1}, TIMEOUT));
        }
        for (String accepted : List.of("http://localhost:8092", "http://[::1]:8092/v1",
                "http://host.docker.internal:8092/v1/chat/completions", "https://example.test/v1")) {
            when(routing.decorativeTarget()).thenReturn(new ModelRouting.DecorativeTarget("visual",
                    accepted, "", "fixture-vision", false));
            assertTrue(client.configured(), accepted);
        }
        assertEquals(0, requests.get());
    }

    @Test void preservesGatewayPrefixesAndDoesNotDuplicateCompletionSuffixes() {
        assertEquals(URI.create("http://localhost:8092/v1/chat/completions"),
                ModelRouting.decorativeEndpoint("http://localhost:8092/"));
        assertEquals(URI.create("https://gateway.example.test/api/v3/chat/completions"),
                ModelRouting.decorativeEndpoint("https://gateway.example.test/api/v3/"));
        assertEquals(URI.create("https://gateway.example.test/v1/chat/completions"),
                ModelRouting.decorativeEndpoint("https://gateway.example.test/v1/chat/completions/"));
    }

    private String localEndpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    }

    private void respond(String finishReason, String content) throws IOException {
        response = json.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", finishReason,
                "message", Map.of("content", content)))));
    }

    private static byte[] body(HttpRequest.BodyPublisher publisher) throws Exception {
        var output = new ByteArrayOutputStream();
        var done = new CompletableFuture<byte[]>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer buffer) {
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
            }
            @Override public void onError(Throwable failure) { done.completeExceptionally(failure); }
            @Override public void onComplete() { done.complete(output.toByteArray()); }
        });
        return done.get(2, TimeUnit.SECONDS);
    }

    private byte[] postedPng() {
        String data = posted.path("messages").path(0).path("content").path(1).path("image_url").path("url").asText();
        String prefix = "data:image/png;base64,";
        assertTrue(data.startsWith(prefix));
        return Base64.getDecoder().decode(data.substring(prefix.length()));
    }

    private static byte[] png(int width, int height) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", bytes);
        return bytes.toByteArray();
    }
}
