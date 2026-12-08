package org.dyh.learnhub.service;

import org.dyh.learnhub.controller.SettingsController;
import org.dyh.learnhub.entity.AppSetting;
import org.dyh.learnhub.mapper.AppSettingMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.dyh.learnhub.service.SettingsService.DEFAULT_CHAT_PROMPT;
import static org.dyh.learnhub.service.SettingsService.KEY_CHAT_PROMPT;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatPromptSettingsTest {
    @Test
    void reportsBuiltInPromptWhenNoOverrideExists() {
        var settings = new SettingsService(mock(AppSettingMapper.class), new MockEnvironment());
        assertThat(settings.snapshot())
                .containsEntry("chatPrompt", settings.effective(KEY_CHAT_PROMPT))
                .containsEntry("chatPromptSource", "default")
                .containsEntry("chatOverridden", false);
    }

    @Test
    void clearingSavedPromptUsesExternalSourceEvenWhenItsTextEqualsTheDefault() {
        var mapper = mock(AppSettingMapper.class);
        var entry = new AppSetting();
        entry.setSettingKey(KEY_CHAT_PROMPT);
        entry.setSettingValue("合成对话提示词");
        var persisted = new AtomicReference<>(entry);
        when(mapper.selectById(KEY_CHAT_PROMPT)).thenAnswer(call -> persisted.get());
        when(mapper.deleteById(KEY_CHAT_PROMPT)).thenAnswer(call -> persisted.getAndSet(null) == null ? 0 : 1);
        var environment = new MockEnvironment().withProperty("ai.chat-prompt", DEFAULT_CHAT_PROMPT);
        var settings = new SettingsService(mapper, environment);
        var controller = new SettingsController(settings);

        assertThat(controller.get().getData())
                .containsEntry("chatPrompt", entry.getSettingValue())
                .containsEntry("chatPromptSource", "custom")
                .containsEntry("chatOverridden", true);
        var result = controller.update(Map.of("chatPrompt", ""));
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(persisted.get()).isNull();
        assertThat(result.getData())
                .containsEntry("chatPrompt", DEFAULT_CHAT_PROMPT)
                .containsEntry("chatPromptSource", "external")
                .containsEntry("chatOverridden", false);
        assertThat(settings.effective(KEY_CHAT_PROMPT)).isEqualTo(DEFAULT_CHAT_PROMPT);
    }
}
