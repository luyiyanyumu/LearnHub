package org.dyh.learnhub.ai;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dyh.learnhub.entity.ModelProfile;
import org.dyh.learnhub.service.ModelProfileService;
import org.dyh.learnhub.service.SettingsService;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 模型分工表：**每个任务各自指向一个模型档案**，集中在这里，一处可查、一处可改。
 *
 * <h3>2026-09 的改造：从"两个位置"到"任意多个档案"</h3>
 * 原来目标只有 {@code main}（云端主模型）与 {@code local}（本地/自建）两个 id，
 * 于是想再接一个 Kimi、或者让"自检"用 A、"wiki"用 B，都只能改代码。
 * 现在目标来自 {@link ModelProfileService} 的**档案列表**（可无限新增），
 * 任务与档案是多对一的关系：`ai.model_for_<task>` 存档案 id。
 *
 * <h3>默认值的依据（都是实测，不是拍脑袋）</h3>
 * <table>
 *   <tr><th>任务</th><th>默认</th><th>依据</th></tr>
 *   <tr><td>chat 对话</td><td>当前激活档案</td><td>要工具调用纪律与回答质量；也是你唯一主动等待的环节</td></tr>
 *   <tr><td>wiki 主题页</td><td><b>本地档案（若有）</b></td><td>批量、长输出、摘要性质；本地 20~35 秒/页、0 元，实测够用</td></tr>
 *   <tr><td>entity 实体页编译</td><td>当前激活档案</td><td>实测本地 8B 三次都翻车（不守跨页规则/标签不稳/结果波动）</td></tr>
 *   <tr><td>impact 影响分析</td><td>当前激活档案</td><td>同上是"跨页判断"，小模型最不稳的一步</td></tr>
 *   <tr><td>lint 语义自检</td><td>当前激活档案</td><td>找矛盾/缺口属判断类，小模型容易"看不出问题"</td></tr>
 *   <tr><td>graph 图谱关联</td><td>当前激活档案</td><td>要严格 JSON 与相关性判断</td></tr>
 *   <tr><td>triple 三元组抽取</td><td>当前激活档案</td><td>关系判错就是往图里写假事实</td></tr>
 *   <tr><td>rerank 检索重排</td><td><b>本地档案（若有）</b></td><td>只排一个列表、输入很短，本地够用且免费（每次提问都要跑）</td></tr>
 *   <tr><td>grounding 答案核对</td><td>当前激活档案</td><td>判断"这句话有没有依据"属于判断类</td></tr>
 *   <tr><td>rewrite 检索词扩展</td><td><b>本地档案（若有）</b></td><td>只在词面 0 命中时兜底，便宜、可以慢</td></tr>
 *   <tr><td>embed 向量</td><td>未配置</td><td>只选择嵌入档案；切换向量空间后需重建索引</td></tr>
 * </table>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelRouting {

    public static final String TASK_CHAT = "chat";
    public static final String TASK_CODE_SEARCH = "code_search";
    public static final String TASK_EMBED = "embed";
    public static final String EMBED_DISABLED = "disabled";
    public static final String EMBED_LEGACY = "legacy";
    public static final String TASK_OCR_TEXT = "ocr_text";
    public static final String TASK_OCR_STRUCTURE = "ocr_structure";
    public static final String TASK_OCR_CLOUD = "ocr_cloud";
    public static final String OCR_DISABLED = "disabled";
    private static final String OCR_LEGACY_DEPLOYMENT = "builtin";
    public static final String TASK_WIKI = "wiki";
    public static final String TASK_ENTITY = "entity";
    public static final String TASK_IMPACT = "impact";
    public static final String TASK_LINT = "lint";
    public static final String TASK_GRAPH = "graph";
    public static final String TASK_REWRITE = "rewrite";
    /** 概念三元组抽取（kg_relation）：严格 JSON + 关系判定，错一条就是一条假事实 */
    public static final String TASK_TRIPLE = "triple";
    /** 检索重排：输入很短、每次提问都要跑，适合便宜/本地 */
    public static final String TASK_RERANK = "rerank";
    /** 阅读器里的翻译：机械任务、可慢，默认与批量摘要类一样优先本地档案 */
    public static final String TASK_TRANSLATE = "translate";
    /** 按原图转写公式：需要具备图片输入能力的档案，避免把 PDF 碎字交给文本模型猜。 */
    public static final String TASK_FORMULA = "formula";
    public static final String TASK_DOCUMENT_VISION = "document_vision";
    public static final String TASK_DECORATIVE = "decorative";
    public static final String DECORATIVE_DISABLED = "disabled";
    private static final String DECORATIVE_LEGACY_DEPLOYMENT = "builtin";
    public static final String VISION_DISABLED = "disabled";
    public static final String VISION_FOLLOW_FORMULA = "follow_formula";
    private static final String CHAT_COMPLETIONS_PATH = "/chat/completions";
    private static final Set<String> DECORATIVE_LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal");

    /** GraphRAG 社区摘要：把一簇概念整体讲成一段话，供"全局视角"的检索用 */
    public static final String TASK_COMMUNITY = "community";
    /** 答案级核对：判断回答有没有超出证据 */
    public static final String TASK_GROUNDING = "grounding";

    /** 任务的默认目标类型：MAIN=当前激活档案，LOCAL=优先本地档案（没有就激活档案） */
    private static final String MAIN = "main";
    private static final String LOCAL = "local";

    /** 任务 → （中文名, 默认目标类型, 说明） */
    private static final Map<String, TaskMeta> META = new LinkedHashMap<>();

    public record TaskMeta(String task, String label, String defaultKind, String why) {
    }

    static {
        META.put(TASK_EMBED, new TaskMeta(TASK_EMBED, "向量嵌入", EMBED_DISABLED,
                "可选：将资料转为语义向量。未配置时使用关键词检索；更换嵌入服务或模型后需重建索引"));
        META.put(TASK_OCR_TEXT, new TaskMeta(TASK_OCR_TEXT, "本地文字 OCR", OCR_DISABLED,
                "识别扫描页和图片中的普通文字"));
        META.put(TASK_OCR_STRUCTURE, new TaskMeta(TASK_OCR_STRUCTURE, "高精度版面 OCR", OCR_DISABLED,
                "识别页面布局、表格和公式"));
        META.put(TASK_OCR_CLOUD, new TaskMeta(TASK_OCR_CLOUD, "云端 OCR", OCR_DISABLED,
                "使用富版面 OCR 解析 PDF、图片和文档"));
        META.put(TASK_CHAT, new TaskMeta(TASK_CHAT, "对话问答", MAIN,
                "你要等的那个环节：工具调用纪律与回答质量都靠它"));
        META.put(TASK_CODE_SEARCH, new TaskMeta(TASK_CODE_SEARCH, "代码智能检索", MAIN,
                "在当前代码范围内反复搜索、读取代码行并归纳可核对的依据"));
        META.put(TASK_WIKI, new TaskMeta(TASK_WIKI, "主题 wiki 生成", LOCAL,
                "批量长输出、摘要性质：本地 20~35 秒/页且 0 元，实测够用"));
        META.put(TASK_ENTITY, new TaskMeta(TASK_ENTITY, "实体/概念页编译", MAIN,
                "跨页判断：实测本地 8B 三次都翻车（不守规则/标签不稳/结果波动），云端 54 秒 8 页质量全 ok"));
        META.put(TASK_IMPACT, new TaskMeta(TASK_IMPACT, "影响分析（该更新哪些页）", MAIN,
                "同为跨页判断，是小模型最不稳的一步"));
        META.put(TASK_LINT, new TaskMeta(TASK_LINT, "语义自检（矛盾/缺口）", MAIN,
                "判断类任务，小模型容易“看不出问题”"));
        META.put(TASK_GRAPH, new TaskMeta(TASK_GRAPH, "知识图谱语义关联", MAIN,
                "要严格 JSON 与相关性判断"));
        META.put(TASK_TRIPLE, new TaskMeta(TASK_TRIPLE, "概念三元组抽取", MAIN,
                "要判定两个概念之间到底是哪种关系（属于/前置/易混），判错就是往图里写假事实"));
        META.put(TASK_RERANK, new TaskMeta(TASK_RERANK, "检索结果重排", MAIN,
                "按候选资料对当前问题的帮助程度重新排序"));
        META.put(TASK_GROUNDING, new TaskMeta(TASK_GROUNDING, "答案核对（有没有依据）", MAIN,
                "判断“这句话有没有被材料支撑”，判不准就会误报或漏报"));
        META.put(TASK_TRANSLATE, new TaskMeta(TASK_TRANSLATE, "阅读器翻译", LOCAL,
                "逐段翻译成中文。在「设置 → 模型 → 大语言模型」中可为阅读器翻译选择档案"));
        META.put(TASK_FORMULA, new TaskMeta(TASK_FORMULA, "公式原图识别", VISION_DISABLED,
                "读取公式高清截图并转写 LaTeX，保留多行、上下标与编号；请选择支持图片输入的模型档案"));
        META.put(TASK_DOCUMENT_VISION, new TaskMeta(TASK_DOCUMENT_VISION, "资料多模态识别", VISION_FOLLOW_FORMULA,
                "识别页面和内容块原图，处理公式与图片，以及补读 OCR 未通过的页面"));
        META.put(TASK_DECORATIVE, new TaskMeta(TASK_DECORATIVE, "OCR 乱码与装饰判断", DECORATIVE_DISABLED,
                "对照原文裁图排除明显的 OCR 乱码和纯装饰内容。请选择支持图片输入的大语言模型档案"));
        META.put(TASK_REWRITE, new TaskMeta(TASK_REWRITE, "检索词扩展（兜底）", LOCAL,
                "只在词面 0 命中时触发，便宜、可以慢"));
        META.put(TASK_COMMUNITY, new TaskMeta(TASK_COMMUNITY, "社区摘要（GraphRAG）", MAIN,
                "把一簇概念**整体**讲清楚，直接决定「全局提问」的回答质量，所以默认不在本地跑 —— "
                        + "本地小模型容易把一簇概念写成几条并列短语，那就等于没有全局视角"));
    }

    /**
     * 全部任务 id —— **任务清单的唯一源头**。
     *
     * <p>设置白名单等地方都必须派生自这里，不要再手写平行清单：曾经漏写
     * triple / rerank / grounding，界面上改那三行会被后端 400 拒掉
     *（"不支持的设置项: ai.model_for_triple"），而前端又把异常吞了 →
     * 用户看到的就是"这个修改不了"。加新任务时只改这一处。
     */
    public static List<String> allTasks() {
        return List.copyOf(META.keySet());
    }

    public static String ocrProvider(String task) {
        if (task == null) return null;
        return switch (task) {
            case TASK_OCR_TEXT -> ModelProfileService.OCR_TESSERACT;
            case TASK_OCR_STRUCTURE -> ModelProfileService.OCR_PPSTRUCTURE;
            case TASK_OCR_CLOUD -> ModelProfileService.OCR_DEEPSEEK;
            default -> null;
        };
    }

    private final SettingsService settingsService;
    private final ModelProfileService profiles;

    /**
     * 一条可选目标 —— 现在直接用模型档案，字段与 {@link ModelProfileService.Target} 对齐。
     * 保留这个 record 是为了让调用方（wiki/entity/lint/…）不用改签名。
     *
     * @param separate 是否本地/自建（旧字段，保留兼容；现在判断依据是基址是否指向本机）
     */
    public record ModelTarget(String id, String label, String baseUrl, String apiKey, String model,
                              boolean separate) {
    }

    /** 是否本地目标（基址指向本机 / provider 是本地推理服务） */
    private static boolean isLocal(String baseUrl, String provider) {
        String u = baseUrl == null ? "" : baseUrl.toLowerCase();
        if (u.contains("localhost") || u.contains("127.0.0.1") || u.contains("host.docker.internal")
                || u.contains("://0.0.0.0")) {
            return true;
        }
        return "ollama".equals(provider) || "lmstudio".equals(provider) || "vllm".equals(provider);
    }

    /** 全部可选目标 = 全部档案 */
    public List<ModelTarget> targets() {
        List<ModelTarget> list = new ArrayList<>();
        for (ModelProfile p : profiles.all()) {
            if (!ModelProfileService.isChat(p)) {
                continue;
            }
            list.add(new ModelTarget(p.getId(), p.getName(), p.getBaseUrl(), p.getApiKey(), p.getModel(),
                    isLocal(p.getBaseUrl(), p.getProvider())));
        }
        if (list.isEmpty()) {
            // 没有任何档案时给一个"旧配置回退"目标，保证界面与调用都不空
            ModelProfileService.Target t = profiles.resolve(null);
            list.add(new ModelTarget("legacy", t.label(), t.baseUrl(), t.apiKey(), t.model(), false));
        }
        return list;
    }

    /** 该任务当前用哪个档案（返回档案 id） */
    public String targetIdOf(String task) {
        String v = settingsService.effective(SettingsService.modelForTaskKey(task));
        if (TASK_DECORATIVE.equals(task)) {
            String id = v == null ? "" : v.trim();
            return id.isEmpty() || DECORATIVE_LEGACY_DEPLOYMENT.equals(id) ? DECORATIVE_DISABLED : id;
        }
        if (isImageTask(task)) return v == null || v.isBlank() ? META.get(task).defaultKind() : v.trim();
        String provider = ocrProvider(task);
        if (provider != null) {
            return ocrTargetId(task, v);
        }
        if (TASK_EMBED.equals(task)) {
            if (v == null || v.isBlank() || EMBED_DISABLED.equals(v.trim())) {
                return EMBED_DISABLED;
            }
            String id = v.trim();
            return EMBED_LEGACY.equals(id) || profiles.all().stream()
                    .anyMatch(p -> p.getId().equals(id) && ModelProfileService.isEmbedding(p))
                    ? id : EMBED_DISABLED;
        }
        TaskMeta m = META.get(task);
        String kind = m == null ? MAIN : m.defaultKind();
        if (v != null && !v.isBlank()) {
            String id = v.trim();
            // 老值 main/local 兼容：main → 激活档案；local → 本地档案（没有就激活档案）
            if (LOCAL.equals(id)) {
                ModelTarget local = firstLocal();
                return local != null ? local.id() : activeIdOrFirst();
            }
            if (MAIN.equals(id)) {
                return activeIdOrFirst();
            }
            // 指向的档案被删了 → 回退默认，别让任务卡死
            if (!profiles.all().stream().anyMatch(p -> p.getId().equals(id) && ModelProfileService.isChat(p))) {
                log.debug("任务 {} 指向的档案 {} 已不存在，回退默认", task, id);
                return LOCAL.equals(kind) ? localOrActive() : activeIdOrFirst();
            }
            return id;
        }
        return LOCAL.equals(kind) ? localOrActive() : activeIdOrFirst();
    }

    public static String ocrTargetId(String task, String configured) {
        String id = configured == null ? "" : configured.trim();
        return id.isEmpty() || OCR_LEGACY_DEPLOYMENT.equals(id) ? META.get(task).defaultKind() : id;
    }

    private String activeIdOrFirst() {
        String active = profiles.activeId();
        List<ModelProfile> all = profiles.all().stream().filter(ModelProfileService::isChat).toList();
        if (active != null && all.stream().anyMatch(p -> p.getId().equals(active))) {
            return active;
        }
        return all.isEmpty() ? "legacy" : all.get(0).getId();
    }

    private String localOrActive() {
        ModelTarget local = firstLocal();
        return local != null ? local.id() : activeIdOrFirst();
    }

    /** 第一个本地目标（没有返回 null） */
    public ModelTarget firstLocal() {
        for (ModelTarget t : targets()) {
            if (t.separate()) {
                return t;
            }
        }
        return null;
    }

    /** 解析出可用的模型目标 */
    public ModelTarget forTask(String task) {
        if (TASK_EMBED.equals(task)) {
            throw new IllegalArgumentException("向量嵌入需通过 EmbeddingClient 的配置快照调用");
        }
        if (ocrProvider(task) != null) throw new IllegalArgumentException("OCR 任务需通过对应的识别客户端调用");
        if (TASK_DECORATIVE.equals(task)) throw new IllegalArgumentException("OCR 乱码与装饰判断需通过原文核对客户端调用");
        if (isImageTask(task)) return imageTarget(task);
        String id = targetIdOf(task);
        for (ModelTarget t : targets()) {
            if (t.id().equals(id)) {
                return t;
            }
        }
        return targets().get(0);
    }

    public static boolean isImageTask(String task) {
        return TASK_FORMULA.equals(task) || TASK_DOCUMENT_VISION.equals(task);
    }

    public static void validateImageAssignment(ModelProfileService profiles, String task, String target) {
        if (VISION_DISABLED.equals(target) || TASK_DOCUMENT_VISION.equals(task) && VISION_FOLLOW_FORMULA.equals(target)) return;
        if (imageProfile(profiles, target) == null) throw new IllegalArgumentException("请选择已开启「支持图片输入」的大语言模型档案");
    }

    private ModelTarget imageTarget(String task) {
        String id = targetIdOf(task);
        if (TASK_DOCUMENT_VISION.equals(task) && VISION_FOLLOW_FORMULA.equals(id)) return imageTarget(TASK_FORMULA);
        if (VISION_DISABLED.equals(id)) return null;
        if (MAIN.equals(id)) id = activeIdOrFirst();
        if (LOCAL.equals(id)) {
            return profiles.all().stream().filter(ModelRouting::eligibleImageProfile)
                    .filter(profile -> isLocal(profile.getBaseUrl(), profile.getProvider()))
                    .findFirst().map(this::targetForImageProfile).orElse(null);
        }
        var profile = imageProfile(profiles, id);
        return profile == null ? null : targetForImageProfile(profile);
    }

    private ModelTarget targetForImageProfile(ModelProfile profile) {
        return new ModelTarget(profile.getId(), profile.getName(), profile.getBaseUrl(), profile.getApiKey(), profile.getModel(),
                isLocal(profile.getBaseUrl(), profile.getProvider()));
    }

    private static ModelProfile imageProfile(ModelProfileService profiles, String id) {
        return profiles.all().stream().filter(profile -> id.equals(profile.getId()) && eligibleImageProfile(profile))
                .findFirst().orElse(null);
    }

    private static boolean eligibleImageProfile(ModelProfile profile) {
        return ModelProfileService.supportsImages(profile) && profile.getBaseUrl() != null && !profile.getBaseUrl().isBlank()
                && profile.getModel() != null && !profile.getModel().isBlank();
    }

    /** 按档案 id 解析（会话级覆盖用它：会话可以自己指定模型） */
    public ModelTarget forProfile(String profileId) {
        if (profileId != null && !profileId.isBlank()) {
            String id = profileId.trim();
            for (ModelProfile profile : profiles.all()) {
                if (!id.equals(profile.getId())) continue;
                if (ModelProfileService.isEmbedding(profile))
                    throw new IllegalArgumentException("向量嵌入档案不能用于对话或生成任务");
                if (ModelProfileService.isOcr(profile))
                    throw new IllegalArgumentException("OCR 档案不能用于对话或生成任务");
            }
            for (ModelTarget t : targets()) {
                if (t.id().equals(id)) {
                    return t;
                }
            }
        }
        return forTask(TASK_CHAT);
    }

    public record DecorativeTarget(String id, String baseUrl, String apiKey, String model, boolean jsonPrefill, String label) {
        public DecorativeTarget(String id, String baseUrl, String apiKey, String model, boolean jsonPrefill) {
            this(id, baseUrl, apiKey, model, jsonPrefill, "");
        }

        @Override public String toString() { return "OCR review profile " + id; }
    }

    /** An unassigned OCR review task leaves candidates for manual review. */
    public DecorativeTarget decorativeTarget() {
        String id = targetIdOf(TASK_DECORATIVE);
        if (DECORATIVE_DISABLED.equals(id)) return null;
        try {
            return requireDecorativeProfile(profiles, id);
        } catch (IllegalArgumentException unavailable) {
            throw new IllegalStateException(unavailable.getMessage(), unavailable);
        }
    }

    public static DecorativeTarget requireDecorativeProfile(ModelProfileService profiles, String id) {
        return profiles.all().stream().filter(profile -> id.equals(profile.getId()) && eligibleDecorativeProfile(profile))
                .map(profile -> new DecorativeTarget(profile.getId(), profile.getBaseUrl(), decorativeKey(profile),
                        profile.getModel().strip(), ModelProfileService.jsonPrefill(profile), profile.getName()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("请选择支持图片输入且服务地址有效的大语言模型档案"));
    }

    private static boolean eligibleDecorativeProfile(ModelProfile profile) {
        if (!eligibleImageProfile(profile) || decorativeEndpoint(profile.getBaseUrl()) == null) return false;
        String key = decorativeKey(profile);
        return key.length() <= 255 && key.chars().allMatch(c -> c > 32 && c < 127);
    }

    private static String decorativeKey(ModelProfile profile) {
        return profile.getApiKey() == null ? "" : profile.getApiKey().strip();
    }

    private static boolean decorativeLocal(URI endpoint) {
        return DECORATIVE_LOCAL_HOSTS.contains(endpoint.getHost().toLowerCase(Locale.ROOT));
    }

    /** Preserve the selected profile's base path, and require HTTPS for remote review. */
    public static URI decorativeEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return null;
        try {
            String normalized = DeepSeekClient.normalizeBase(baseUrl);
            URI base = URI.create(normalized);
            if (base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null
                    || base.getRawFragment() != null || base.getPort() == 0 || base.getPort() > 65535) return null;
            boolean local = decorativeLocal(base);
            if (!"https".equalsIgnoreCase(base.getScheme()) && !(local && "http".equalsIgnoreCase(base.getScheme()))) return null;
            String path = base.getRawPath();
            if (path.endsWith(CHAT_COMPLETIONS_PATH)) return base;
            return URI.create(normalized + (local && path.isEmpty() ? "/v1" : "") + CHAT_COMPLETIONS_PATH);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** 给界面用的分工表（含默认与理由、当前指向哪个档案） */
    public List<Map<String, Object>> table() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskMeta m : META.values()) {
            // 「对话问答」**不出现在分工表里**：它的模型是在智能体界面按会话选的
            //（每个会话可固定一个档案，选"默认"则走当前激活档案）。
            // 列在这里会让人以为必须在这里配，而改了它对已有会话也不生效 —— 徒增困惑。
            // 注意 TASK_CHAT 本身仍然在用（chatOnce 的默认目标就是它），只是不展示。
            if (TASK_CHAT.equals(m.task())) {
                continue;
            }
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("task", m.task());
            o.put("label", m.label());
            o.put("why", m.why());
            o.put("defaultKind", m.defaultKind());
            // 设置接口里这个任务对应的字段名（如 modelForTranslate）。
            // 前端 SettingsDialog 用它 PUT，**不要再自己拼** —— 详见 SettingsController 的注释：
            // 这份映射由 SettingsController 派生，加新任务时只改 META 即可。
            o.put("field", SettingsService.modelForTaskField(m.task()));
            if (TASK_EMBED.equals(m.task())) {
                addEmbeddingRow(o);
                out.add(o);
                continue;
            }
            if (TASK_DECORATIVE.equals(m.task())) {
                addDecorativeRow(o);
                out.add(o);
                continue;
            }
            if (isImageTask(m.task())) {
                addImageRow(o, m.task());
                out.add(o);
                continue;
            }
            String ocrProvider = ocrProvider(m.task());
            if (ocrProvider != null) {
                addOcrRow(o, m.task(), ocrProvider);
                out.add(o);
                continue;
            }
            String id = targetIdOf(m.task());
            o.put("target", id);
            ModelTarget t = forTask(m.task());
            o.put("targetLabel", t.label());
            o.put("model", t.model());
            o.put("local", t.separate());
            out.add(o);
        }
        return out;
    }

    private void addImageRow(Map<String, Object> row, String task) {
        var options = new ArrayList<Map<String, Object>>();
        options.add(imageOption(VISION_DISABLED, "未配置", "", false));
        if (TASK_DOCUMENT_VISION.equals(task)) options.add(imageOption(VISION_FOLLOW_FORMULA, "跟随公式原图识别", "", false));
        for (var profile : profiles.all()) {
            if (eligibleImageProfile(profile)) options.add(imageOption(profile.getId(), profile.getName(), profile.getModel(),
                    isLocal(profile.getBaseUrl(), profile.getProvider())));
        }
        var effective = imageTarget(task);
        String id = targetIdOf(task);
        if ((MAIN.equals(id) || LOCAL.equals(id)) && effective != null) id = effective.id();
        row.put("purpose", ModelProfileService.PURPOSE_CHAT);
        row.put("requiresImages", true);
        row.put("target", id);
        row.put("targetLabel", VISION_FOLLOW_FORMULA.equals(id) ? "跟随公式原图识别"
                : effective != null ? effective.label() : VISION_DISABLED.equals(id) ? "未配置" : "所选图片档案不可用");
        row.put("model", effective == null ? "" : effective.model());
        row.put("local", effective != null && effective.separate());
        row.put("configured", effective != null);
        if (effective == null) row.put("reason", "请在大语言模型档案中开启「支持图片输入」，再为该任务选择档案");
        row.put("targets", options);
    }

    private void addDecorativeRow(Map<String, Object> row) {
        List<Map<String, Object>> options = new ArrayList<>();
        options.add(imageOption(DECORATIVE_DISABLED, "未配置", "", true));
        for (ModelProfile profile : profiles.all()) {
            if (eligibleDecorativeProfile(profile)) options.add(imageOption(profile.getId(), profile.getName(), profile.getModel(),
                    decorativeLocal(decorativeEndpoint(profile.getBaseUrl()))));
        }
        String id = targetIdOf(TASK_DECORATIVE);
        var selected = options.stream().filter(option -> id.equals(option.get("id"))).findFirst().orElse(null);
        row.put("purpose", ModelProfileService.PURPOSE_CHAT);
        row.put("requiresImages", true);
        row.put("target", id);
        if (selected == null) {
            selected = imageOption(id, "所选图片档案不可用", "", false);
            row.put("reason", "请选择支持图片输入且服务地址有效的大语言模型档案");
        } else if (DECORATIVE_DISABLED.equals(id)) {
            row.put("reason", "待核对内容会保留，供人工核对");
        }
        row.put("configured", !row.containsKey("reason"));
        row.put("targetLabel", selected.get("label"));
        row.put("model", selected.get("model"));
        row.put("local", selected.get("local"));
        row.put("targets", options);
    }

    private static Map<String, Object> imageOption(String id, String label, String model, boolean local) {
        return Map.of("id", id, "label", label, "model", model, "purpose", ModelProfileService.PURPOSE_CHAT, "local", local);
    }

    private void addOcrRow(Map<String, Object> row, String task, String provider) {
        List<Map<String, Object>> options = new ArrayList<>();
        options.add(ocrOption(OCR_DISABLED, "未配置", "", provider));
        for (ModelProfile profile : profiles.all()) {
            if (matchesOcr(profile, provider)) options.add(ocrOption(profile.getId(), profile.getName(), profile.getModel(), provider));
        }
        String id = targetIdOf(task);
        var selected = options.stream().filter(option -> id.equals(option.get("id"))).findFirst().orElse(null);
        row.put("purpose", ModelProfileService.PURPOSE_OCR);
        row.put("provider", provider);
        row.put("target", id);
        if (selected == null) {
            selected = ocrOption(id, "所选 OCR 档案不可用", "", provider);
            row.put("reason", "请选择协议匹配的 OCR 档案");
        } else if (OCR_DISABLED.equals(id)) {
            row.put("reason", "可在上方新增 OCR 档案并选用");
        }
        row.put("configured", !row.containsKey("reason"));
        row.put("targetLabel", selected.get("label"));
        row.put("model", selected.get("model"));
        row.put("local", selected.get("local"));
        row.put("targets", options);
    }

    private static boolean matchesOcr(ModelProfile profile, String provider) {
        return ModelProfileService.isOcr(profile) && provider.equals(profile.getProvider());
    }

    private static Map<String, Object> ocrOption(String id, String label, String model, String provider) {
        return Map.of("id", id, "label", label, "model", model == null ? "" : model,
                "purpose", ModelProfileService.PURPOSE_OCR, "provider", provider,
                "local", !ModelProfileService.OCR_DEEPSEEK.equals(provider));
    }

    private void addEmbeddingRow(Map<String, Object> row) {
        String id = targetIdOf(TASK_EMBED);
        List<Map<String, Object>> options = new ArrayList<>();
        options.add(embeddingOption(EMBED_DISABLED, "未配置（仅关键词检索）", "", false));
        String legacyModel = legacyValue(SettingsService.KEY_EMBED_MODEL, EmbeddingClient.DEFAULT_MODEL);
        options.add(embeddingOption(EMBED_LEGACY, "兼容旧嵌入配置", legacyModel, true));
        EmbeddingClient.Snapshot snapshot = EmbeddingClient.Snapshot.disabled("未配置向量嵌入模型，使用关键词检索");
        String label = "未配置（仅关键词检索）";
        boolean local = false;
        ModelProfile selected = null;
        for (ModelProfile profile : profiles.all()) {
            if (!ModelProfileService.isEmbedding(profile)) continue;
            boolean isLocal = isLocal(profile.getBaseUrl(), profile.getProvider());
            options.add(embeddingOption(profile.getId(), profile.getName(), profile.getModel(), isLocal));
            if (profile.getId().equals(id)) {
                selected = profile;
                label = profile.getName();
                local = isLocal;
            }
        }
        try {
            if (EMBED_LEGACY.equals(id)) {
                snapshot = EmbeddingClient.Snapshot.of(legacyModel,
                        legacyValue(SettingsService.KEY_EMBED_BASE_URL, EmbeddingClient.DEFAULT_BASE_URL), "ollama", null);
                label = "兼容旧嵌入配置";
                local = true;
            }
            if (selected != null)
                snapshot = EmbeddingClient.Snapshot.of(selected.getModel(), selected.getBaseUrl(), selected.getProvider(),
                        selected.getApiKey(), selected.getName());
        } catch (IllegalArgumentException e) {
            snapshot = EmbeddingClient.Snapshot.disabled(e.getMessage());
        }
        row.put("target", id);
        row.put("targetLabel", label);
        row.put("configured", snapshot.configured());
        row.put("model", snapshot.model());
        row.put("effectiveModel", snapshot.model());
        row.put("reason", snapshot.reason());
        row.put("local", local);
        row.put("targets", options);
    }

    private String legacyValue(String key, String fallback) {
        String value = settingsService.effective(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static Map<String, Object> embeddingOption(String id, String label, String model, boolean local) {
        return Map.of("id", id, "label", label, "model", model == null ? "" : model,
                "purpose", ModelProfileService.PURPOSE_EMBEDDING, "local", local);
    }

    /** 是否云端（用于日志/界面提示"这一步会花 token"） */
    public boolean isCloud(String task) {
        return !forTask(task).separate();
    }
}
