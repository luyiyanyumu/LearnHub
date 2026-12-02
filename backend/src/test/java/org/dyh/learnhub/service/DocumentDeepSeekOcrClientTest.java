package org.dyh.learnhub.service;

import org.dyh.learnhub.entity.ModelProfile;
import org.dyh.learnhub.ai.ModelRouting;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DocumentDeepSeekOcrClientTest {
    private static final String RESPONSE = """
            \n
            {"object":"ocr.result","purpose":"rich_layout_recognition","page_count":2,"pages":[
              {"index":0,"text":"<｜ref｜>text<｜/ref｜><｜box｜>[[10,20,990,80]]<｜/box｜>\\n合成示例","finish_reason":"stop"},
              {"index":1,"text":"合成截断页","finish_reason":"length"}
            ]}
            """;

    @TempDir Path temp;
    private Path source;
    private ModelProfileService profiles;
    private HttpClient transport;
    private DocumentDeepSeekOcrClient client;

    @BeforeEach void setUp() throws Exception {
        source = Files.writeString(temp.resolve("合成教材.pdf"), "%PDF synthetic bytes");
        profiles = mock(ModelProfileService.class);
        transport = mock(HttpClient.class);
        var settings = mock(SettingsService.class);
        when(settings.effective(SettingsService.modelForTaskKey(ModelRouting.TASK_OCR_CLOUD))).thenReturn("selected");
        useProfile(profile("selected", "https://api.deepseek.com/v1/", "sk-selected-synthetic"));
        client = new DocumentDeepSeekOcrClient(new OcrModelRouting(settings, profiles, mock(), mock()), transport);
    }

    @Test void uploadsMultipartToSelectedProfileAndPreservesPageAndTruncationInformation() throws Exception {
        reply(200, RESPONSE);

        var pages = client.recognize(source, "PDF", Duration.ofMinutes(5)).pages();
        assertEquals(2, pages.size());
        assertEquals(0, pages.getFirst().index());
        assertTrue(pages.getFirst().text().contains("[[10,20,990,80]]"));
        assertTrue(pages.getFirst().text().endsWith("\n合成示例"));
        assertEquals("length", pages.getLast().finishReason());

        var request = capture();
        assertEquals(URI.create("https://api.deepseek.com/v1/tools/ocr"), request.uri());
        assertEquals("POST", request.method());
        assertEquals(Duration.ofSeconds(180), request.timeout().orElseThrow());
        assertEquals("Bearer sk-selected-synthetic", request.headers().firstValue("Authorization").orElseThrow());
        var contentType = request.headers().firstValue("Content-Type").orElseThrow();
        var boundary = contentType.substring("multipart/form-data; boundary=".length());
        String body = body(request.bodyPublisher().orElseThrow());
        assertEquals("--" + boundary + "\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\n"
                + "rich_layout_recognition\r\n--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"document.pdf\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n%PDF synthetic bytes\r\n--" + boundary + "--\r\n", body);

        var caps = client.capabilities();
        assertTrue((boolean) caps.get("available"));
        assertEquals("selected", caps.get("profile"));
        assertEquals("rich_layout_recognition", caps.get("purpose"));
        assertFalse(caps.toString().contains("sk-selected-synthetic"));
        verify(profiles, never()).all();
        verify(profiles, never()).activeId();
    }

    @Test void rejectsInvalidAssignedProfilesWithoutSendingAnUploadOrCredentialProbe() {
        var embedding = profile("embedding", "https://api.deepseek.com", "synthetic-embedding");
        embedding.setPurpose(ModelProfileService.PURPOSE_EMBEDDING);
        for (var invalid : new ModelProfile[]{
                profile("userinfo", "https://api.deepseek.com@example.test", "userinfo-secret"),
                profile("fake-origin", "https://example.test@api.deepseek.com", "fake-origin-secret"),
                profile("non-tls", "http://api.deepseek.com", "unencrypted-secret"),
                profile("port", "https://api.deepseek.com:65536", "port-secret"),
                profile("empty", "https://api.deepseek.com", " "),
                profile("header", "https://api.deepseek.com", "secret\r\nX-Extra: value"),
                embedding}) {
            useProfile(invalid);
            assertFalse((boolean) client.capabilities().get("available"));
            assertThrows(IllegalStateException.class, () -> client.recognize(source, "pdf", Duration.ofSeconds(1)));
        }
        verifyNoInteractions(transport);
    }

    @Test void sendsJfifAsJpegAndNeverResubmitsTheMultipartBody() throws Exception {
        var image = Files.writeString(temp.resolve("synthetic.jfif"), "synthetic image bytes");
        reply(200, RESPONSE);
        client.recognize(image, "jfif", Duration.ofSeconds(1));

        var publisher = capture().bodyPublisher().orElseThrow();
        assertTrue(body(publisher).contains("filename=\"document.jpg\""));
        assertEquals("DeepSeek OCR 原件已提交，无法自动重发",
                assertThrows(ExecutionException.class, () -> body(publisher)).getCause().getMessage());
    }

    @Test void rejectsUnexpectedPageIndexesAndSuccessfulHttpBusinessErrors() {
        reply(200, RESPONSE.replace("\"index\":1", "\"index\":0"));
        assertThrows(IllegalStateException.class, () -> client.recognize(source, "pdf", Duration.ofSeconds(1)));

        reply(200, "\n\n{\"error\":{\"message\":\"synthetic-private-error-body\"}}");
        var failure = assertThrows(IllegalStateException.class,
                () -> client.recognize(source, "pdf", Duration.ofSeconds(1)));
        assertFalse(failure.getMessage().contains("synthetic-private-error-body"));
    }

    @Test void reportsHttpErrorsWithoutEchoingUpstreamContents() {
        reply(402, "synthetic-private-error-body");
        var failure = assertThrows(IllegalStateException.class,
                () -> client.recognize(source, "pdf", Duration.ofSeconds(1)));
        assertTrue(failure.getMessage().contains("账户余额不足"));
        assertFalse(failure.getMessage().contains("synthetic-private-error-body"));
        verify(transport, times(1)).sendAsync(any(HttpRequest.class), handler());
    }

    @Test void exposesKnownUpstreamSizeRejectionWithoutEchoingItsBody() {
        reply(413, "synthetic-private-error-body");
        var failure = assertThrows(DocumentDeepSeekOcrClient.FileTooLarge.class,
                () -> client.recognize(source, "pdf", Duration.ofSeconds(1)));
        assertEquals("DeepSeek OCR 原件超过 100 MiB", failure.getMessage());
        verify(transport, times(1)).sendAsync(any(HttpRequest.class), handler());
    }

    @Test void rejectsAnOversizeLocalFileBeforeStartingAnUpload() throws Exception {
        var oversized = temp.resolve("synthetic-oversized.pdf");
        try (var file = FileChannel.open(oversized, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.SPARSE)) {
            file.write(ByteBuffer.wrap(new byte[]{1}), DocumentDeepSeekOcrClient.MAX_FILE_BYTES);
        }
        assertThrows(DocumentDeepSeekOcrClient.FileTooLarge.class,
                () -> client.recognize(oversized, "pdf", Duration.ofSeconds(1)));
        verifyNoInteractions(transport);
    }

    @Test void cancelsLocalWaitingWhenTheTimeBudgetExpiresWithoutResubmitting() {
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(transport.sendAsync(any(HttpRequest.class), handler())).thenReturn(pending);
        var failure = assertThrows(IllegalStateException.class,
                () -> client.recognize(source, "pdf", Duration.ofMillis(30)));
        assertTrue(failure.getMessage().contains("超时"));
        assertTrue(pending.isCancelled());
        verify(transport, times(1)).sendAsync(any(HttpRequest.class), handler());
    }

    private void reply(int status, String body) {
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> result = (HttpResponse<byte[]>) mock(HttpResponse.class);
        when(result.statusCode()).thenReturn(status);
        when(result.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(transport.sendAsync(any(HttpRequest.class), handler())).thenReturn(CompletableFuture.completedFuture(result));
    }

    private static HttpResponse.BodyHandler<byte[]> handler() {
        return ArgumentMatchers.any();
    }

    private HttpRequest capture() {
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).sendAsync(request.capture(), handler());
        return request.getValue();
    }

    private static String body(HttpRequest.BodyPublisher publisher) throws Exception {
        var collected = new ByteArrayOutputStream();
        var done = new CompletableFuture<String>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer bytes) {
                byte[] chunk = new byte[bytes.remaining()];
                bytes.get(chunk);
                collected.writeBytes(chunk);
            }
            @Override public void onError(Throwable failure) { done.completeExceptionally(failure); }
            @Override public void onComplete() { done.complete(collected.toString(StandardCharsets.UTF_8)); }
        });
        return done.get(2, TimeUnit.SECONDS);
    }

    private static ModelProfile profile(String id, String baseUrl, String key) {
        var profile = new ModelProfile();
        profile.setId(id);
        profile.setName(id);
        profile.setPurpose(ModelProfileService.PURPOSE_OCR);
        profile.setProvider(ModelProfileService.OCR_DEEPSEEK);
        profile.setBaseUrl(baseUrl);
        profile.setApiKey(key);
        return profile;
    }

    private void useProfile(ModelProfile profile) {
        when(profiles.ocrProfile("selected", ModelProfileService.OCR_DEEPSEEK)).thenReturn(profile);
    }
}
