package org.dyh.learnhub.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.dyh.learnhub.ai.ModelRouting;
import org.dyh.learnhub.entity.ModelProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.dyh.learnhub.service.ModelProfileService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OcrModelRoutingTest {
    @TempDir Path temporary;
    private HttpServer server;
    private String host;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private SettingsService settings;
    private ModelProfileService profiles;
    private OcrModelRouting routing;
    private DocumentOcrClient basic;
    private DocumentStructureClient structure;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        host = "http://127.0.0.1:" + server.getAddress().getPort();
        settings = mock(SettingsService.class);
        profiles = mock(ModelProfileService.class);
        ObjectProvider<DocumentOcrClient> basicProvider = mock();
        ObjectProvider<DocumentStructureClient> structureProvider = mock();
        routing = new OcrModelRouting(settings, profiles, basicProvider, structureProvider);
        basic = new DocumentOcrClient(routing);
        structure = new DocumentStructureClient(routing);
        when(basicProvider.getObject()).thenReturn(basic);
        when(structureProvider.getObject()).thenReturn(structure);
    }

    @AfterEach void stop() { server.stop(0); }

    @Test void unassignedAndLegacyTasksAreUnavailableWithoutReadingProfilesOrCallingServices() {
        var cloud = new DocumentDeepSeekOcrClient(routing);
        for (String target : List.of("", "builtin", ModelRouting.OCR_DISABLED)) {
            for (String task : List.of(ModelRouting.TASK_OCR_TEXT, ModelRouting.TASK_OCR_STRUCTURE, ModelRouting.TASK_OCR_CLOUD)) {
                when(settings.effective(SettingsService.modelForTaskKey(task))).thenReturn(target);
            }
            assertEquals(false, basic.capabilities().get("available"));
            assertEquals(false, structure.capabilities().get("available"));
            assertEquals(false, cloud.capabilities().get("available"));
            assertThrows(IllegalStateException.class, () -> basic.recognize(new byte[]{1}, Duration.ofSeconds(2)));
            assertThrows(IllegalStateException.class, () -> structure.recognize(new byte[]{1}, Duration.ofSeconds(2)));
            assertThrows(IllegalStateException.class, () -> cloud.recognize(temporary.resolve("unused.pdf"), "pdf", Duration.ofSeconds(2)));
        }
        assertTrue(requests.isEmpty());
        verifyNoInteractions(profiles);
    }

    @Test void localProfileTemplatesLeaveTheAddressForTheUserToSupply() {
        var templates = ModelProfileService.presets().stream()
                .filter(row -> PURPOSE_OCR.equals(row.get("purpose"))).toList();

        assertEquals(List.of(OCR_TESSERACT, OCR_PPSTRUCTURE, OCR_DEEPSEEK),
                templates.stream().map(row -> row.get("provider")).toList());
        assertEquals(List.of("", "", "https://api.deepseek.com"),
                templates.stream().map(row -> row.get("baseUrl")).toList());
    }

    @Test void configuredTextAndLayoutServicesUseTypedHealthAndImageEndpointsWithTheirOwnKeys() {
        var text = route(ModelRouting.TASK_OCR_TEXT, OCR_TESSERACT, "text", "/text", "test-text-key");
        var layout = route(ModelRouting.TASK_OCR_STRUCTURE, OCR_PPSTRUCTURE, "layout", "/layout", "test-layout-key");

        assertEquals(true, routing.probe(text).get("ok"));
        assertEquals(true, routing.probe(layout).get("ok"));
        assertEquals("test-sidecar", basic.recognize(new byte[]{1, 2}, Duration.ofSeconds(2)).engine());
        assertEquals(20, structure.recognize(new byte[]{3, 4}, Duration.ofSeconds(2)).width());

        assertEquals(List.of("/text/health", "/layout/health", "/text/ocr", "/layout/ocr"),
                requests.stream().map(Request::path).toList());
        assertEquals(List.of("Bearer test-text-key", "Bearer test-layout-key", "Bearer test-text-key", "Bearer test-layout-key"),
                requests.stream().map(Request::authorization).toList());
        assertEquals("image/png", requests.get(2).contentType());
        assertArrayEquals(new byte[]{3, 4}, requests.get(3).body());
    }

    @Test void compatibleCloudGatewayUsesOnlyTheExplicitKeyAndItsConfiguredPath() throws IOException {
        var profile = route(ModelRouting.TASK_OCR_CLOUD, OCR_DEEPSEEK, "gateway", "/gateway/v1", "test-cloud-key");
        var cloud = new DocumentDeepSeekOcrClient(routing);
        Path source = Files.writeString(temporary.resolve("synthetic.pdf"), "%PDF synthetic body");

        assertEquals(false, cloud.capabilities().get("official"));
        assertFalse(cloud.capabilities().toString().contains("test-cloud-key"));
        assertEquals(true, routing.probe(profile).get("validatedOnly"));
        assertTrue(requests.isEmpty());
        assertEquals("Synthetic OCR", cloud.recognize(source, "pdf", Duration.ofSeconds(2)).pages().getFirst().text());

        var upload = requests.getFirst();
        assertEquals("/gateway/v1/tools/ocr", upload.path());
        assertEquals("Bearer test-cloud-key", upload.authorization());
        assertTrue(upload.contentType().startsWith("multipart/form-data; boundary="));
        assertTrue(new String(upload.body(), StandardCharsets.US_ASCII).contains("rich_layout_recognition"));
        verify(profiles, never()).all();
    }

    @Test void processingBatchPinsEndpointAndAStaleSelectionDoesNotFallBack() {
        String task = ModelRouting.TASK_OCR_TEXT;
        route(task, OCR_TESSERACT, "stable", "/stable", "test-stable-key");

        try (var ignored = routing.pinBatch()) {
            assertTrue(basic.configured());
            when(settings.effective(SettingsService.modelForTaskKey(task))).thenReturn(ModelRouting.OCR_DISABLED);
            assertEquals(true, basic.capabilities().get("available"));
        }
        assertEquals(false, basic.capabilities().get("available"));
        assertEquals(List.of("/stable/health"), requests.stream().map(Request::path).toList());
        assertEquals("Bearer test-stable-key", requests.getLast().authorization());

        when(settings.effective(SettingsService.modelForTaskKey(task))).thenReturn("foreign-profile");
        when(profiles.ocrProfile("foreign-profile", OCR_TESSERACT)).thenThrow(new IllegalArgumentException("not OCR"));
        assertEquals(false, basic.capabilities().get("available"));
        assertThrows(IllegalStateException.class, () -> basic.recognize(new byte[]{1}, Duration.ofSeconds(2)));
        assertEquals(1, requests.size());
    }

    @Test void restrictedAddressesAndRedirectsCannotRerouteAnUploadOrKey() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> OcrModelRouting.validateProfile(
                profile(OCR_DEEPSEEK, "insecure", "http://example.test", "test-cloud-key")));
        assertThrows(IllegalArgumentException.class, () -> OcrModelRouting.validateProfile(
                profile(OCR_TESSERACT, "embedded", "https://user:pass@example.test", "")));
        assertThrows(IllegalArgumentException.class, () -> OcrModelRouting.validateProfile(
                profile(OCR_PPSTRUCTURE, "query", "https://example.test?key=secret", "")));

        route(ModelRouting.TASK_OCR_CLOUD, OCR_DEEPSEEK, "redirect", "/redirect", "test-cloud-key");
        var cloud = new DocumentDeepSeekOcrClient(routing);
        Path source = Files.writeString(temporary.resolve("synthetic.pdf"), "%PDF synthetic body");
        assertThrows(IllegalStateException.class, () -> cloud.recognize(source, "pdf", Duration.ofSeconds(2)));
        assertEquals(List.of("/redirect/v1/tools/ocr"), requests.stream().map(Request::path).toList());
    }

    private ModelProfile route(String task, String engine, String id, String path, String key) {
        var selected = profile(engine, id, host + path, key);
        when(settings.effective(SettingsService.modelForTaskKey(task))).thenReturn(id);
        when(profiles.ocrProfile(id, engine)).thenReturn(selected);
        return selected;
    }

    private static ModelProfile profile(String engine, String id, String address, String key) {
        var profile = new ModelProfile();
        profile.setId(id);
        profile.setName(id);
        profile.setPurpose(PURPOSE_OCR);
        profile.setProvider(engine);
        profile.setBaseUrl(address);
        profile.setApiKey(key);
        return profile;
    }

    private record Request(String path, String authorization, String contentType, byte[] body) { }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            requests.add(new Request(path, exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Content-Type"), exchange.getRequestBody().readAllBytes()));
            if (path.startsWith("/redirect/")) {
                exchange.getResponseHeaders().set("Location", host + "/unexpected");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            String response;
            if (path.contains("/tools/ocr"))
                response = "{\"object\":\"ocr.result\",\"purpose\":\"rich_layout_recognition\",\"page_count\":1,"
                        + "\"pages\":[{\"index\":0,\"text\":\"Synthetic OCR\",\"finish_reason\":\"stop\"}]}";
            else if (path.startsWith("/layout/"))
                response = "{\"ready\":true,\"engine\":\"pp-structurev3\",\"version\":\"synthetic\",\"profile\":\"high-quality-v2\",\"width\":20,\"height\":20,\"blocks\":[]}";
            else
                response = "{\"ok\":true,\"engine\":\"test-sidecar\",\"version\":\"synthetic\",\"width\":20,\"height\":20,\"blocks\":[]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
