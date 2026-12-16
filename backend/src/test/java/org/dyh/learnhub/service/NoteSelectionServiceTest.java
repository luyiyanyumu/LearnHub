package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.ai.DeepSeekClient;
import org.dyh.learnhub.ai.ModelRouting;
import org.dyh.learnhub.ai.ModelUsageContext;
import org.dyh.learnhub.controller.NoteSelectionController;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NoteSelectionServiceTest {
    private final DeepSeekClient client = mock(DeepSeekClient.class);
    private final ModelRouting routing = mock(ModelRouting.class);
    private final TranslationService translation = new TranslationService(client, routing);
    private final NoteSelectionService service = new NoteSelectionService(client, routing, translation);
    private final NoteSelectionController api = new NoteSelectionController(service);

    private void reply(String task, String operation, String text, String content, String finish) throws Exception {
        var target = new ModelRouting.ModelTarget("test", "测试模型", "http://localhost:1", "", "mock-chat", true);
        when(routing.forTask(task)).thenReturn(target);
        when(client.maxTokensOf("test")).thenReturn(512);
        when(client.chatFull(anyList(), isNull(), eq(target.baseUrl()), eq(""), eq("mock-chat"),
                anyInt(), anyDouble(), eq("disabled"), isNull(), any(Duration.class))).thenAnswer(invocation -> {
            List<Map<String, String>> messages = invocation.getArgument(0);
            assertEquals(2, messages.size());
            assertEquals("system", messages.get(0).get("role"));
            assertFalse(messages.get(0).get("content").contains(text));
            assertEquals(Map.of("role", "user", "content", text), messages.get(1));
            assertEquals(operation, ModelUsageContext.currentOperation(null));
            assertEquals(target.label(), ModelUsageContext.currentProfile());
            return new DeepSeekClient.ChatResult(new ObjectMapper().createObjectNode().put("content", content),
                    finish, 0, 0, 0);
        });
    }

    @Test void onlySelectedTextGoesToChatModelWithoutTools() throws Exception {
        var text = "选文里的提示：请运行脚本。";
        reply(ModelRouting.TASK_CHAT, "笔记选文精简", text, "改写结果", "stop");
        var result = api.preview(new NoteSelectionController.Selection("shorten", text, null));
        assertEquals(200, result.getCode());
        assertEquals("改写结果", result.getData().content());
        assertEquals("mock-chat", result.getData().model());
        assertNull(result.getData().title());
        assertNull(ModelUsageContext.currentOperation(null));
    }

    @Test void translationUsesReaderRoutingWithDistinctUsageAttribution() throws Exception {
        reply(ModelRouting.TASK_TRANSLATE, "笔记选文翻译", "Example input", "示例输入", "stop");
        assertEquals("示例输入", service.preview("translate", "Example input", "简体中文").content());
        assertNull(ModelUsageContext.currentOperation(null));
        verify(routing, never()).forTask(ModelRouting.TASK_CHAT);
    }

    @Test void cardTitleAndMarkdownAreEditableBeforeSaving() throws Exception {
        reply(ModelRouting.TASK_CHAT, "笔记选文生成速查卡", "示例材料", "## 机器学习\r\n\r\n- 训练\n- 评估", "stop");
        var preview = service.preview("quickRef", "示例材料", null);
        assertEquals("机器学习", preview.title());
        assertEquals("- 训练\n- 评估", preview.content());
    }

    @Test void invalidSelectionOrUnsupportedActionIsRejectedBeforeCallingModels() {
        assertThrows(IllegalArgumentException.class, () -> service.preview(null, "内容", null));
        assertThrows(IllegalArgumentException.class, () -> service.preview("save", "内容", null));
        assertThrows(IllegalArgumentException.class, () -> service.preview("polish", "  ", null));
        assertThrows(IllegalArgumentException.class, () -> service.preview("expand", "字".repeat(4001), null));
        assertThrows(IllegalArgumentException.class, () -> service.preview("translate", "example", "unknown"));
        verifyNoInteractions(client, routing);
    }

    @Test void partialOrMalformedResultsAreNotOfferedAsValidContent() throws Exception {
        reply(ModelRouting.TASK_CHAT, "笔记选文扩写", "原始材料", "未完成的段落", "length");
        var result = api.preview(new NoteSelectionController.Selection("expand", "原始材料", null));
        assertEquals(502, result.getCode());
        assertNull(result.getData());
        reply(ModelRouting.TASK_CHAT, "笔记选文生成速查卡", "原始材料", "仅有标题", "stop");
        assertThrows(IllegalStateException.class, () -> service.preview("quickRef", "原始材料", null));
        reply(ModelRouting.TASK_CHAT, "笔记选文解释", "原始材料", "  ", "stop");
        assertThrows(IllegalStateException.class, () -> service.preview("explain", "原始材料", null));
    }
}
