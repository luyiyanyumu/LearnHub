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
    void refreshesObsoleteBuiltInSearchInstructionsInAnOtherwiseCustomPrompt() {
        String custom = "按我的格式回答。\r\n5. 系统每轮会自动检索你自己的笔记与速查卡，把相关片段附在【自动检索到的相关记录】里："
                + "\r\n   优先采用这些内容；如果里面没有相关的，再用 search_knowledge 主动检索，或直接回答。"
                + "\r\n核对我的课程资料时引用原文。";
        var mapper = mock(AppSettingMapper.class);
        var entry = new AppSetting();
        entry.setSettingValue(custom);
        when(mapper.selectById(KEY_CHAT_PROMPT)).thenReturn(entry);
        var settings = new SettingsService(mapper, new MockEnvironment());
        String active = settings.effective(KEY_CHAT_PROMPT);
        assertThat(active).startsWith("按我的格式回答。\r\n5. ").endsWith("\r\n核对我的课程资料时引用原文。")
                .contains("根据本轮问题决定是否查工作台").doesNotContain("每轮会自动检索", "优先采用这些内容");
        assertThat(settings.snapshot()).containsEntry("chatPrompt", active).containsEntry("chatPromptSource", "custom");
        assertThat(entry.getSettingValue()).isEqualTo(custom);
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
