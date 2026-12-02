package org.dyh.learnhub.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dyh.learnhub.ai.DeepSeekClient;
import org.dyh.learnhub.ai.EmbeddingClient;
import org.dyh.learnhub.config.AiProperties;
import org.dyh.learnhub.entity.ModelProfile;
import org.dyh.learnhub.mapper.ModelProfileMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ModelProfilePurposeTest {
    private final ModelProfileMapper mapper = mock(ModelProfileMapper.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final Map<String, ModelProfile> stored = new LinkedHashMap<>();
    private ModelProfileService service;
    private ObjectProvider<EmbeddingClient> embeddingProvider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "model-profile-test"), ModelProfile.class);
        ObjectProvider<DeepSeekClient> chatProvider = mock(ObjectProvider.class);
        embeddingProvider = mock(ObjectProvider.class);
        service = new ModelProfileService(mapper, settings, new AiProperties(), chatProvider, embeddingProvider);
        when(mapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(stored.values()));
        when(mapper.selectById(any())).thenAnswer(invocation -> stored.get(invocation.<String>getArgument(0)));
        when(mapper.insert(any(ModelProfile.class))).thenAnswer(invocation -> {
            ModelProfile profile = invocation.getArgument(0);
            stored.put(profile.getId(), profile);
            return 1;
        });
    }

    @Test
    void newEmbeddingProfileDoesNotBecomeDefaultChatAndKeyRemainsMasked() {
        Map<String, Object> view = service.create(body("embedding"));
        assertThat(view).containsEntry("purpose", "embedding").containsEntry("active", false).containsEntry("hasKey", true);
        assertThat(view.toString()).doesNotContain("fixture-key-only");
        verify(settings, never()).update(eq(ModelProfileService.SETTING_ACTIVE), any());
    }

    @Test
    void omittedPurposeIsChatForLegacyClientsAndFirstChatActivates() {
        Map<String, Object> payload = new LinkedHashMap<>(body("chat"));
        payload.remove("purpose");
        Map<String, Object> view = service.create(payload);
        assertThat(view.get("purpose")).isEqualTo("chat");
        assertThat(view).containsEntry("supportsImages", null).containsEntry("jsonPrefill", null);
        verify(settings).update(eq(ModelProfileService.SETTING_ACTIVE), eq(String.valueOf(view.get("id"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void imageInputIsExplicitAndRemainsSetWhenOlderClientsEditProfiles() {
        var payload = new LinkedHashMap<>(body("chat"));
        payload.put("supportsImages", true);
        var view = service.create(payload);
        String id = view.get("id").toString();
        assertThat(view).containsEntry("supportsImages", true).doesNotContainKey("apiKey");
        assertThat(ModelProfileService.supportsImages(stored.get(id))).isTrue();

        assertThat(service.update(id, Map.of("name", "renamed fixture"))).containsEntry("supportsImages", true);
        assertThat(service.update(id, Map.of("supportsImages", false))).containsEntry("supportsImages", false);
        assertThat(ModelProfileService.supportsImages(stored.get(id))).isFalse();

        var reset = new LinkedHashMap<String, Object>();
        reset.put("supportsImages", null);
        assertThat(service.update(id, reset)).containsEntry("supportsImages", null);
        ArgumentCaptor<LambdaUpdateWrapper<ModelProfile>> updates = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper, times(3)).update(isNull(), updates.capture());
        assertThat(updates.getAllValues()).allSatisfy(update -> assertThat(update.getSqlSet()).contains("supports_images="));
    }

    @Test
    void onlyChatProfilesCanDeclareImageInputAndChangingPurposeClearsTheCapability() {
        var invalid = new LinkedHashMap<>(body("embedding"));
        invalid.put("supportsImages", true);
        assertThatIllegalArgumentException().isThrownBy(() -> service.create(invalid)).withMessageContaining("仅对话模型");
        invalid.put("purpose", "chat");
        invalid.put("supportsImages", "true");
        assertThatIllegalArgumentException().isThrownBy(() -> service.create(invalid)).withMessageContaining("布尔值");
        verify(mapper, never()).insert(any(ModelProfile.class));

        ModelProfile chat = profile("secondary", "chat", "https://example.test/v1");
        chat.setSupportsImages(true);
        stored.put(chat.getId(), chat);
        assertThat(service.update(chat.getId(), Map.of("purpose", "embedding")))
                .containsEntry("purpose", "embedding").containsEntry("supportsImages", null);
        assertThat(stored.get(chat.getId()).getSupportsImages()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void jsonContinuationIsStoredOnlyWhileTheProfileSupportsImages() {
        var payload = new LinkedHashMap<>(body("chat"));
        payload.put("supportsImages", true);
        payload.put("jsonPrefill", true);
        var created = service.create(payload);
        String id = created.get("id").toString();
        assertThat(created).containsEntry("jsonPrefill", true).doesNotContainKey("apiKey");
        assertThat(ModelProfileService.jsonPrefill(stored.get(id))).isTrue();

        assertThat(service.update(id, Map.of("name", "renamed fixture"))).containsEntry("jsonPrefill", true);
        assertThat(service.update(id, Map.of("jsonPrefill", false))).containsEntry("jsonPrefill", false);
        assertThat(service.update(id, Map.of("jsonPrefill", true))).containsEntry("jsonPrefill", true);
        assertThat(service.update(id, Map.of("supportsImages", false))).containsEntry("jsonPrefill", null);
        assertThat(stored.get(id).getJsonPrefill()).isNull();
        ArgumentCaptor<LambdaUpdateWrapper<ModelProfile>> updates = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper, times(4)).update(isNull(), updates.capture());
        assertThat(updates.getValue().getSqlSet()).contains("json_prefill=");
    }

    @Test
    void enablingJsonContinuationRequiresAnImageEnabledChatProfile() {
        var payload = new LinkedHashMap<>(body("chat"));
        payload.put("jsonPrefill", true);
        assertThatIllegalArgumentException().isThrownBy(() -> service.create(payload)).withMessageContaining("支持图片输入");
        payload.put("supportsImages", true);
        payload.put("jsonPrefill", "true");
        assertThatIllegalArgumentException().isThrownBy(() -> service.create(payload)).withMessageContaining("布尔值");
        verify(mapper, never()).insert(any(ModelProfile.class));

        ModelProfile secondary = profile("secondary", "chat", "http://localhost:8092/v1");
        secondary.setSupportsImages(true);
        secondary.setJsonPrefill(true);
        stored.put(secondary.getId(), secondary);
        assertThat(service.update(secondary.getId(), Map.of("purpose", "embedding")))
                .containsEntry("purpose", "embedding").containsEntry("jsonPrefill", null);
        assertThat(secondary.getJsonPrefill()).isNull();
    }

    @Test
    void invalidPurposeIsRejectedWithoutDatabaseWrite() {
        assertThatThrownBy(() -> service.create(body("unknown"))).hasMessageContaining("用途");
        verify(mapper, never()).insert(any(ModelProfile.class));
    }

    @Test
    void embeddingCannotBeActivatedOrResolvedForChat() {
        stored.put("vector", profile("vector", "embedding", "http://localhost:11434/v1"));
        assertThatThrownBy(() -> service.activate("vector")).hasMessageContaining("不能设为对话");
        assertThatThrownBy(() -> service.resolve("vector")).hasMessageContaining("不能用于对话");
        assertThatThrownBy(() -> service.requireChatProfile("vector")).hasMessageContaining("只能选择对话");
        verify(settings, never()).update(any(), any());
    }

    @Test
    void activeChatCannotBeConvertedToEmbeddingUntilAnotherChatIsActivated() {
        stored.put("chat", profile("chat", "chat", "https://example.test/v1"));
        when(settings.effective(ModelProfileService.SETTING_ACTIVE)).thenReturn("chat");
        assertThatThrownBy(() -> service.update("chat", Map.of("purpose", "embedding"))).hasMessageContaining("请先激活");
        verify(mapper, never()).update(any(), any());
        assertThat(stored.get("chat").getPurpose()).isEqualTo("chat");
    }

    @Test
    void implicitResolutionAndLocalSelectionSkipEmbeddingProfiles() {
        stored.put("vector", profile("vector", "embedding", "http://localhost:11434/v1"));
        stored.put("chat", profile("chat", null, "https://example.test/v1"));
        when(settings.effective(ModelProfileService.SETTING_ACTIVE)).thenReturn("vector");
        assertThat(service.resolve(null).id()).isEqualTo("chat");
        assertThat(service.firstLocal()).isNull();
        assertThat(service.chatProfiles()).extracting(ModelProfile::getId).containsExactly("chat");
    }

    @Test
    void embeddingLookupIsStrictAndDoesNotUseChatFallback() {
        ModelProfile embedding = profile("vector", "embedding", "http://localhost:11434/v1");
        stored.put("vector", embedding);
        stored.put("chat", profile("chat", "chat", "https://example.test/v1"));
        assertThat(service.embeddingProfile("vector")).isSameAs(embedding);
        assertThatThrownBy(() -> service.embeddingProfile("missing")).hasMessageContaining("不存在");
        assertThatThrownBy(() -> service.embeddingProfile("chat")).hasMessageContaining("用途");
    }

    @Test
    void profileTestUsesEmbeddingClientWithoutChatRequest() {
        stored.put("vector", profile("vector", "embedding", "http://localhost:11434/v1"));
        EmbeddingClient client = mock(EmbeddingClient.class);
        EmbeddingClient.Snapshot snapshot = EmbeddingClient.Snapshot.of("fixture-model", "http://127.0.0.1:1", "ollama", "");
        when(embeddingProvider.getIfAvailable()).thenReturn(client);
        when(client.snapshotForProfile("vector")).thenReturn(snapshot);
        when(client.probe(snapshot)).thenReturn(Map.of("ok", true, "dimension", 3));
        assertThat(service.probe("vector")).containsEntry("dimension", 3);
        verify(client).probe(snapshot);
    }

    @Test
    void ocrProfilesUseSeparateTypedTargetsAndCannotBecomeChatOrEmbedding() {
        var view = service.create(ocrBody("tesseract", "http://document-ocr:8083", ""));
        String id = view.get("id").toString();
        assertThat(view).containsEntry("purpose", "ocr").containsEntry("active", false).containsEntry("hasKey", false);
        assertThat(service.ocrProfile(id, "tesseract")).isSameAs(stored.get(id));
        assertThat(service.chatProfiles()).isEmpty();
        assertThatThrownBy(() -> service.resolve(id)).hasMessageContaining("不能用于对话");
        assertThatThrownBy(() -> service.activate(id)).hasMessageContaining("不能设为对话");
        assertThatThrownBy(() -> service.embeddingProfile(id)).hasMessageContaining("用途");
        assertThatThrownBy(() -> service.ocrProfile(id, "ppstructure")).hasMessageContaining("不匹配");
        assertThatThrownBy(() -> service.ocrProfile(id, "deepseek")).hasMessageContaining("不匹配");
        verify(settings, never()).update(eq(ModelProfileService.SETTING_ACTIVE), any());
    }

    @Test
    void dedicatedOcrProfileValidatesTheAddressAndMasksItsOwnKey() {
        assertThatThrownBy(() -> service.create(ocrBody("deepseek_ocr", "http://gateway.example.test", "fixture-ocr-secret")))
                .hasMessageContaining("HTTPS");
        assertThatThrownBy(() -> service.create(ocrBody("deepseek_ocr", "https://gateway.example.test/ocr", "")))
                .hasMessageContaining("API Key");
        assertThatThrownBy(() -> service.create(ocrBody("ppstructure", "http://user@document-structure:8084", "")))
                .hasMessageContaining("凭据");
        assertThatThrownBy(() -> service.create(ocrBody("openai", "https://gateway.example.test/ocr", "")))
                .hasMessageContaining("OCR 档案");
        var view = service.create(ocrBody("deepseek_ocr", "https://gateway.example.test/ocr", "fixture-ocr-secret"));
        assertThat(view).containsEntry("provider", "deepseek_ocr").containsEntry("hasKey", true).doesNotContainKey("apiKey");
        assertThat(view.toString()).doesNotContain("fixture-ocr-secret");
        assertThat(service.ocrProfile(view.get("id").toString(), "deepseek_ocr").getApiKey()).isEqualTo("fixture-ocr-secret");
        assertThat(ModelProfileService.presets()).filteredOn(item -> "ocr".equals(item.get("purpose")))
                .extracting(item -> item.get("provider")).containsExactly("tesseract", "ppstructure", "deepseek_ocr");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testingAnOcrProfileUsesItsOwnProbe() {
        var payload = ocrBody("ppstructure", "http://document-structure:8084", "");
        String id = service.create(payload).get("id").toString();
        ObjectProvider<OcrModelRouting> provider = mock(ObjectProvider.class);
        OcrModelRouting routing = mock(OcrModelRouting.class);
        when(provider.getIfAvailable()).thenReturn(routing);
        when(routing.probe(stored.get(id))).thenReturn(Map.of("ok", true));
        service.setOcrRoutingProvider(provider);
        assertThat(service.probe(id)).containsEntry("ok", true);
        verify(routing).probe(stored.get(id));
        verifyNoInteractions(embeddingProvider);
    }

    private static Map<String, Object> ocrBody(String provider, String url, String key) {
        return Map.of("name", "fixture OCR", "provider", provider, "purpose", "ocr",
                "baseUrl", url, "model", provider, "apiKey", key);
    }

    private static Map<String, Object> body(String purpose) {
        return Map.of("name", "fixture profile", "provider", "custom", "purpose", purpose,
                "baseUrl", "https://example.test/v1", "model", "fixture-model", "apiKey", "fixture-key-only");
    }

    private static ModelProfile profile(String id, String purpose, String base) {
        ModelProfile profile = new ModelProfile();
        profile.setId(id);
        profile.setName(id);
        profile.setPurpose(purpose);
        profile.setProvider("custom");
        profile.setModel("fixture-model");
        profile.setBaseUrl(base);
        return profile;
    }
}
