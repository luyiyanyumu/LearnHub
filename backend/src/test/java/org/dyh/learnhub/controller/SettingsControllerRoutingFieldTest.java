package org.dyh.learnhub.controller;

import org.dyh.learnhub.ai.ModelRouting;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.entity.ModelProfile;
import org.dyh.learnhub.service.ModelProfileService;
import org.dyh.learnhub.service.SettingsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「模型分工」字段的契约测试。
 *
 * <h3>它守的是哪次事故</h3>
 * 2026-10：界面里给「阅读器翻译」那一行选档案 → 弹出
 * 「切换失败：不支持的设置项: modelForTranslate」，值根本没写进去。原因是
 * {@code SettingsController.FIELD_MAPPING} 里任务字段是**一行行手写的**，
 * 新增 {@code translate / formula} 任务时没跟着 {@link ModelRouting#allTasks()} 补一行
 *（同一个错此前已犯过三次：triple / rerank / grounding）。
 *
 * <p>这类故障单测最容易漏：跑业务流的测试只覆盖已登记的任务，漏登记的那个任务在测试里根本碰不到。
 * 所以这里直接检查映射与下发的字段本身 —— 任务清单里每个任务，都必须有一个能进白名单、
 * 能翻译成正确内部键的字段名；而分工表下发给前端的 {@code field} 必须与它同源。
 */
class SettingsControllerRoutingFieldTest {

    @Test
    @DisplayName("任务清单里每个任务都能通过 PUT /api/settings 改（字段能翻译成 ai.model_for_<task>）")
    @SuppressWarnings("unchecked")
    void everyTaskHasAnAcceptedField() {
        List<String> bad = new ArrayList<>();
        for (String task : ModelRouting.allTasks()) {
            String field = SettingsService.modelForTaskField(task);
            String value = "profile-for-" + task;
            // 每个任务一套独立的 mock：某一条失败不会污染下一条的断言
            SettingsService svc = mock(SettingsService.class);
            SettingsController ctl = new SettingsController(svc);

            Result<?> res = ctl.update(Map.of(field, value));
            if (res.getCode() != 200) {
                bad.add(field + "：" + res.getMsg());
                continue;
            }
            ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
            verify(svc).updateAll(captor.capture());
            String expectedKey = SettingsService.modelForTaskKey(task);
            String actual = captor.getValue().get(expectedKey);
            if (!value.equals(actual)) {
                bad.add(field + " 应翻译为 " + expectedKey + " → '" + value + "'，实际是 '" + actual
                        + "'（整份翻译：" + captor.getValue() + "）");
            }
            assertEquals("modelFor" + Character.toUpperCase(task.charAt(0)) + task.substring(1), field);
        }
        assertTrue(bad.isEmpty(), "这些任务在设置接口里走不通（漏登记 / 拼写不一致）：\n  "
                + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("分工表下发的 field 与设置接口的派生同名（前端因此不用自己拼字段名）")
    @SuppressWarnings("unchecked")
    void routingTableCarriesTheSettingsFieldName() {
        List<Map<String, Object>> table = routing().table();
        List<String> tasks = new ArrayList<>();
        for (Map<String, Object> row : table) {
            String task = String.valueOf(row.get("task"));
            tasks.add(task);
            assertEquals(SettingsService.modelForTaskField(task), row.get("field"),
                    "分工表第 " + task + " 行下发的 field 与设置接口的派生不一致");
            // 下发的字段名必须真的能用（而不是"看起来对"）
            SettingsService svc = mock(SettingsService.class);
            SettingsController ctl = new SettingsController(svc);
            Result<?> res = ctl.update(Map.of(String.valueOf(row.get("field")), "prof-1"));
            assertEquals(200, res.getCode(),
                    "分工表下发的 field 用不了：" + row.get("field") + " → " + res.getMsg());
            ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
            verify(svc).updateAll(captor.capture());
            assertEquals("prof-1", captor.getValue().get(SettingsService.modelForTaskKey(task)));
        }
        assertTrue(tasks.containsAll(List.of("translate", "formula", "document_vision")),
                "翻译、公式和资料多模态识别必须出现在分工表里：" + tasks);
        // 「对话问答」刻意不出现在分工表里（模型在智能体界面按会话选），见 ModelRouting.table()
        assertFalse(tasks.contains("chat"), "对话不分工表里出现：" + tasks);
    }

    private static ModelRouting routing() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        ModelProfile p = new ModelProfile();
        p.setId("prof-1");
        p.setName("云端");
        p.setProvider("deepseek");
        p.setBaseUrl("https://api.deepseek.com");
        p.setModel("deepseek-flash");
        when(profiles.all()).thenReturn(List.of(p));
        when(profiles.activeId()).thenReturn("prof-1");
        return new ModelRouting(settings, profiles);
    }

    @Test
    @DisplayName("接口能收的每个字段，其内部键都在 SettingsService 白名单里（否则 500 且值写不进去）")
    void everyMappedKeyIsWhitelisted() {
        List<String> unknown = new ArrayList<>();
        for (Map.Entry<String, String> e : SettingsController.fieldMapping().entrySet()) {
            if (!SettingsService.knownKeys().contains(e.getValue())) {
                unknown.add(e.getKey() + " → " + e.getValue());
            }
        }
        assertTrue(unknown.isEmpty(),
                "这些字段接口收下了、但 SettingsService.update() 会抛「不支持的设置项」（界面只看到 500）：\n  "
                        + String.join("\n  ", unknown));
    }

    @Test
    @DisplayName("未登记字段仍然 400、且不会进入更新（避免错键静默把别的设置盖掉）")
    void unknownFieldIsRejectedAndDoesNotMutate() {
        SettingsService svc = mock(SettingsService.class);
        SettingsController ctl = new SettingsController(svc);
        Map<String, String> body = new LinkedHashMap<>();
        body.put("polishPrompt", "...");      // 历史遗留字段：已迁到 skills/markdown-polish/SKILL.md
        body.put("modelForUnknownTask", "x"); // 任务清单里没有这个任务
        Result<?> res = ctl.update(body);
        assertEquals(400, res.getCode(), "未登记字段必须 400");
        assertTrue(res.getMsg().startsWith("不支持的设置项"),
                "错误信息应明确说「不支持的设置项」，实际：" + res.getMsg());
        verify(svc, never()).updateAll(any());
    }

    @Test
    @DisplayName("任务 → 字段名 的换算约定稳定（前端 SettingsDialog 也按这个拼，这条断言是两端契约的安全锁）")
    void fieldNameContractIsStable() {
        LinkedHashMap<String, String> expected = new LinkedHashMap<>();
        expected.put("chat", "modelForChat");
        expected.put("wiki", "modelForWiki");
        expected.put("entity", "modelForEntity");
        expected.put("impact", "modelForImpact");
        expected.put("lint", "modelForLint");
        expected.put("graph", "modelForGraph");
        expected.put("triple", "modelForTriple");
        expected.put("rerank", "modelForRerank");
        expected.put("grounding", "modelForGrounding");
        expected.put("rewrite", "modelForRewrite");
        expected.put("translate", "modelForTranslate");
        expected.put("formula", "modelForFormula");
        expected.put("document_vision", "modelForDocument_vision");
        expected.put("decorative", "modelForDecorative");
        expected.put("ocr_text", "modelForOcr_text");
        expected.put("ocr_structure", "modelForOcr_structure");
        expected.put("ocr_cloud", "modelForOcr_cloud");
        expected.forEach((task, field) ->
                assertEquals(field, SettingsService.modelForTaskField(task),
                        "约定变了：前端 SettingsDialog.fieldOfTask 与后端派生会一起坏掉"));
    }

    @Test
    void ocrRowsShowOnlyTheirEngineAndKeepAnUnavailableOverrideVisible() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        var chat = profile("chat-id", "chat", "deepseek");
        var text = profile("text-id", "ocr", "tesseract");
        var structure = profile("structure-id", "ocr", "ppstructure");
        var cloud = profile("cloud-id", "ocr", "deepseek_ocr");
        when(profiles.all()).thenReturn(List.of(chat,text,structure,cloud));
        when(settings.effective("ai.model_for_ocr_structure")).thenReturn("removed-id");
        when(settings.effective("ai.model_for_ocr_cloud")).thenReturn("cloud-id");
        var routing = new ModelRouting(settings,profiles);
        List<Map<String,Object>> table = routing.table();
        assertOcrRow(table, "ocr_text", "tesseract", "disabled", "text-id");
        assertOcrRow(table, "ocr_structure", "ppstructure", "removed-id", "structure-id");
        assertOcrRow(table, "ocr_cloud", "deepseek_ocr", "cloud-id", "cloud-id");
        assertFalse((Boolean)table.stream().filter(row -> "ocr_structure".equals(row.get("task")))
                .findFirst().orElseThrow().get("configured"));
        assertThrows(IllegalArgumentException.class,() -> routing.forTask("ocr_cloud"));
        assertThrows(IllegalArgumentException.class,() -> routing.forProfile("cloud-id"));
        assertEquals(List.of("chat-id"),routing.targets().stream().map(ModelRouting.ModelTarget::id).toList());
    }

    @Test
    void ocrDefaultsAndOldDeploymentAssignmentsAreUnconfigured() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        when(profiles.resolve(null)).thenReturn(new ModelProfileService.Target("legacy", "旧版对话配置",
                "https://fixture.example.test", "", "fixture-model", null, null, null, null));
        var routing = new ModelRouting(settings, profiles);
        when(settings.effective("ai.model_for_ocr_text")).thenReturn("builtin");
        when(settings.effective("ai.model_for_ocr_cloud")).thenReturn("builtin");
        for (String task : List.of("ocr_text", "ocr_structure", "ocr_cloud")) {
            var row = rowFor(routing, task);
            assertEquals("disabled", row.get("target"));
            assertEquals("未配置", row.get("targetLabel"));
            assertEquals(false, row.get("configured"));
            assertEquals(List.of("disabled"), optionsOf(row));
        }

        var controller = new SettingsController(settings, profiles);
        assertEquals(200, controller.update(Map.of("modelForOcr_text", "disabled", "modelForOcr_cloud", "disabled")).getCode());
        verify(settings).updateAll(Map.of("ai.model_for_ocr_text", "disabled", "ai.model_for_ocr_cloud", "disabled"));
        verify(profiles, never()).ocrProfile(any(), any());
    }

    @Test
    void settingAnOcrTaskValidatesItsSpecificEngineBeforePersisting() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        SettingsController ctl = new SettingsController(settings,profiles);
        when(profiles.ocrProfile("wrong-profile","ppstructure")).thenThrow(new IllegalArgumentException("OCR 引擎不匹配"));
        when(profiles.ocrProfile("builtin","deepseek_ocr")).thenThrow(new IllegalArgumentException("OCR 档案不存在"));
        assertEquals(400,ctl.update(Map.of("modelForOcr_structure","wrong-profile")).getCode());
        assertEquals(400,ctl.update(Map.of("modelForOcr_cloud","builtin")).getCode());
        verify(settings,never()).updateAll(any());
        assertEquals(200,ctl.update(Map.of("modelForOcr_structure","structure-profile","modelForOcr_cloud","cloud-profile")).getCode());
        verify(profiles).ocrProfile("structure-profile","ppstructure");
        verify(profiles).ocrProfile("cloud-profile","deepseek_ocr");
        verify(profiles,never()).requireChatProfile(any());
        verify(settings).updateAll(Map.of("ai.model_for_ocr_structure","structure-profile","ai.model_for_ocr_cloud","cloud-profile"));
    }

    @Test
    void visualTasksRequireExplicitImageCapabilityAndHaveIndependentAssignments() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        var active = profile("active-text", "chat", "custom");
        active.setModel("synthetic-looks-like-vision");
        active.setSupportsImages(false);
        var formula = profile("formula-visual", "chat", "custom");
        formula.setModel("synthetic-neutral-model");
        formula.setSupportsImages(true);
        var document = profile("document-visual", "chat", "custom");
        document.setModel("qwen3:8b"); // The synthetic endpoint can assign a misleading alias.
        document.setSupportsImages(true);
        var legacy = profile("legacy-chat", "chat", "custom");
        var vector = profile("vector-profile", "embedding", "custom");
        when(profiles.all()).thenReturn(List.of(active, formula, document, legacy, vector));
        when(profiles.activeId()).thenReturn(active.getId());
        var routing = new ModelRouting(settings, profiles);

        assertEquals(active.getId(), routing.forTask(ModelRouting.TASK_CHAT).id());
        assertEquals("disabled", routing.targetIdOf(ModelRouting.TASK_FORMULA));
        assertNull(routing.forTask(ModelRouting.TASK_FORMULA));
        assertEquals("follow_formula", routing.targetIdOf(ModelRouting.TASK_DOCUMENT_VISION));
        assertNull(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION));
        assertEquals(true, rowFor(routing, "formula").get("requiresImages"));
        assertEquals(List.of("disabled", formula.getId(), document.getId()), optionsOf(rowFor(routing, "formula")));
        assertEquals(List.of("disabled", "follow_formula", formula.getId(), document.getId()), optionsOf(rowFor(routing, "document_vision")));

        var controller = new SettingsController(settings, profiles);
        assertEquals(400, controller.update(Map.of("modelForFormula", active.getId())).getCode());
        assertEquals(400, controller.update(Map.of("modelForFormula", "follow_formula")).getCode());
        assertEquals(400, controller.update(Map.of("modelForDocument_vision", legacy.getId())).getCode());
        verify(settings, never()).updateAll(any());

        assertEquals(200, controller.update(Map.of("modelForFormula", formula.getId())).getCode());
        verify(settings).updateAll(Map.of("ai.model_for_formula", formula.getId()));
        when(settings.effective("ai.model_for_formula")).thenReturn(formula.getId());
        assertEquals(formula.getId(), routing.forTask(ModelRouting.TASK_FORMULA).id());
        assertEquals(formula.getId(), routing.forTask(ModelRouting.TASK_DOCUMENT_VISION).id());
        assertEquals(formula.getModel(), rowFor(routing, "document_vision").get("model"));

        assertEquals(200, controller.update(Map.of("modelForDocument_vision", document.getId())).getCode());
        verify(settings).updateAll(Map.of("ai.model_for_document_vision", document.getId()));
        when(settings.effective("ai.model_for_document_vision")).thenReturn(document.getId());
        assertEquals(document.getId(), routing.forTask(ModelRouting.TASK_DOCUMENT_VISION).id());
        assertEquals(formula.getId(), routing.forTask(ModelRouting.TASK_FORMULA).id());

        assertEquals(200, controller.update(Map.of("modelForDocument_vision", "disabled")).getCode());
        verify(settings).updateAll(Map.of("ai.model_for_document_vision", "disabled"));
        when(settings.effective("ai.model_for_document_vision")).thenReturn("disabled");
        assertNull(routing.forTask(ModelRouting.TASK_DOCUMENT_VISION));
        assertEquals(active.getId(), routing.forTask(ModelRouting.TASK_CHAT).id());
    }

    @Test
    void decorativeRoutingOffersLocalAndHttpsImageProfilesButRequiresExplicitAssignment() {
        SettingsService settings = mock(SettingsService.class);
        ModelProfileService profiles = mock(ModelProfileService.class);
        var cloud = profile("cloud", "chat", "openai");
        cloud.setBaseUrl("https://localhost.example.test/v1");
        cloud.setSupportsImages(true);
        cloud.setApiKey("fixture-cloud-key");
        var insecureCloud = profile("insecure-cloud", "chat", "openai");
        insecureCloud.setBaseUrl("http://localhost.example.test/v1");
        insecureCloud.setSupportsImages(true);
        var local = profile("local-vision", "chat", "custom");
        local.setBaseUrl("http://host.docker.internal:8123/v1/");
        local.setModel("qwen3:8b");
        local.setSupportsImages(true);
        local.setJsonPrefill(true);
        var customVision = profile("custom-local", "chat", "custom");
        customVision.setBaseUrl(local.getBaseUrl());
        customVision.setSupportsImages(true);
        var localText = profile("local-text", "chat", "custom");
        localText.setBaseUrl(local.getBaseUrl());
        localText.setModel("synthetic-vision-looking-model");
        localText.setSupportsImages(false);
        var undeclared = profile("local-legacy", "chat", "custom");
        undeclared.setBaseUrl(local.getBaseUrl());
        var embed = profile("local-vector", "embedding", "ollama");
        embed.setBaseUrl("http://127.0.0.1:11434");
        when(profiles.all()).thenReturn(List.of(cloud, insecureCloud, local, customVision, localText, undeclared, embed));
        var routing = new ModelRouting(settings, profiles);
        assertNull(routing.decorativeTarget());
        var row = decorativeRow(routing);
        assertEquals("OCR 乱码与装饰判断", row.get("label"));
        assertEquals("disabled", row.get("target"));
        assertEquals("未配置", row.get("targetLabel"));
        assertEquals("", row.get("model"));
        assertEquals("chat", row.get("purpose"));
        assertEquals(true, row.get("requiresImages"));
        assertEquals(false, row.get("configured"));
        assertEquals("待核对内容会保留，供人工核对", row.get("reason"));
        assertEquals(List.of("disabled", "cloud", "local-vision", "custom-local"), optionsOf(row));

        when(settings.effective("ai.model_for_decorative")).thenReturn("builtin");
        assertNull(routing.decorativeTarget());
        assertEquals("disabled", decorativeRow(routing).get("target"));
        assertEquals("未配置", decorativeRow(routing).get("targetLabel"));
        assertEquals(false, decorativeRow(routing).get("configured"));
        assertThrows(IllegalArgumentException.class, () -> routing.forTask("decorative"));

        when(settings.effective("ai.model_for_decorative")).thenReturn("local-vision");
        var selected = routing.decorativeTarget();
        assertEquals("local-vision", selected.id());
        assertEquals(local.getBaseUrl(), selected.baseUrl());
        assertEquals(local.getModel(), selected.model());
        assertEquals("fixture-key", selected.apiKey());
        assertTrue(selected.jsonPrefill());
        assertEquals(true, decorativeRow(routing).get("configured"));
        assertEquals(true, decorativeRow(routing).get("local"));
        when(settings.effective("ai.model_for_decorative")).thenReturn("custom-local");
        assertFalse(routing.decorativeTarget().jsonPrefill());
        when(settings.effective("ai.model_for_decorative")).thenReturn("cloud");
        var selectedCloud = routing.decorativeTarget();
        assertEquals(cloud.getId(), selectedCloud.id());
        assertEquals(cloud.getBaseUrl(), selectedCloud.baseUrl());
        assertEquals(cloud.getModel(), selectedCloud.model());
        assertEquals("fixture-cloud-key", selectedCloud.apiKey());
        assertFalse(selectedCloud.jsonPrefill());
        assertEquals(true, decorativeRow(routing).get("configured"));
        assertEquals(false, decorativeRow(routing).get("local"));
        when(settings.effective("ai.model_for_decorative")).thenReturn("local-text");
        assertThrows(IllegalStateException.class, routing::decorativeTarget);
        assertEquals("所选图片档案不可用", decorativeRow(routing).get("targetLabel"));
        assertEquals(false, decorativeRow(routing).get("configured"));
        when(settings.effective("ai.model_for_decorative")).thenReturn("disabled");
        assertNull(routing.decorativeTarget());
        assertEquals("未配置", decorativeRow(routing).get("targetLabel"));
        assertEquals(false, decorativeRow(routing).get("configured"));

        var controller = new SettingsController(settings, profiles);
        assertEquals(400, controller.update(Map.of("modelForDecorative", "insecure-cloud")).getCode());
        assertEquals(400, controller.update(Map.of("modelForDecorative", "local-text")).getCode());
        assertEquals(400, controller.update(Map.of("modelForDecorative", "builtin")).getCode());
        verify(settings, never()).updateAll(any());
        assertEquals(200, controller.update(Map.of("modelForDecorative", "cloud")).getCode());
        assertEquals(200, controller.update(Map.of("modelForDecorative", "local-vision")).getCode());
        assertEquals(200, controller.update(Map.of("modelForDecorative", "disabled")).getCode());
        verify(settings).updateAll(Map.of("ai.model_for_decorative", "cloud"));
        verify(settings).updateAll(Map.of("ai.model_for_decorative", "local-vision"));
        verify(settings).updateAll(Map.of("ai.model_for_decorative", "disabled"));
    }

    private static Map<String, Object> decorativeRow(ModelRouting routing) {
        return rowFor(routing, "decorative");
    }

    private static Map<String, Object> rowFor(ModelRouting routing, String task) {
        return routing.table().stream().filter(row -> task.equals(row.get("task"))).findFirst().orElseThrow();
    }

    private static List<String> optionsOf(Map<String, Object> row) {
        return ((List<?>) row.get("targets")).stream().map(option -> ((Map<?, ?>) option).get("id").toString()).toList();
    }

    private static void assertOcrRow(List<Map<String,Object>> table, String task, String provider, String target, String profile) {
        var row = table.stream().filter(candidate -> task.equals(candidate.get("task"))).findFirst().orElseThrow();
        assertEquals("ocr",row.get("purpose"));
        assertEquals(provider,row.get("provider"));
        assertEquals(target,row.get("target"));
        var choices = (List<?>)row.get("targets");
        List<String> expected = List.of("disabled", profile);
        assertEquals(expected, choices.stream().map(option -> ((Map<?,?>)option).get("id")).toList());
    }

    private static ModelProfile profile(String id,String purpose,String provider) {
        ModelProfile p = new ModelProfile();
        p.setId(id);
        p.setName(id);
        p.setPurpose(purpose);
        p.setProvider(provider);
        p.setBaseUrl("https://fixture.example.test");
        p.setModel("fixture-model");
        p.setApiKey("fixture-key");
        return p;
    }
}
