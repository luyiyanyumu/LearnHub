package org.dyh.learnhub.controller;

import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dyh.learnhub.ai.AgentService;
import org.dyh.learnhub.ai.ModelUsageRun;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.dto.AiChatRequest;
import org.dyh.learnhub.dto.AiPolishRequest;
import org.dyh.learnhub.dto.AiTestRequest;
import org.dyh.learnhub.dto.NoteMergeLocateRequest;
import org.dyh.learnhub.dto.NoteMergeRequest;
import org.dyh.learnhub.dto.NoteMergeSectionRequest;
import org.dyh.learnhub.entity.AgentSession;
import org.dyh.learnhub.service.AgentSessionService;
import org.dyh.learnhub.service.SkillService;
import org.dyh.learnhub.vo.AiChatVO;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.util.StringUtils;

import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 智能体接口：
 * <ul>
 *   <li>GET  /api/ai/status        查询配置状态（是否已配 Key / 当前模型）</li>
 *   <li>POST /api/ai/polish        语言润色 / 整理格式（编辑器内按钮）</li>
 *   <li>POST /api/ai/polish-stream 同上，但以 SSE 持续回报分段进度</li>
 *   <li>POST /api/ai/chat          对话（支持函数调用自动操作工作台数据）</li>
 *   <li>GET  /api/ai/skills        技能清单（润色/整理格式的提示词来自 skills/&lt;id&gt;/SKILL.md）</li>
 * </ul>
 *
 * <p>关于 {@code /polish-stream}：<b>它不套统一返回体</b>（{@code Result}）。
 * SSE 是逐事件推送的，每个事件的 data 就是要用的载荷本身：
 * <pre>
 *   event: progress  data: {"stage":"start","total":3}
 *   event: progress  data: {"stage":"chunk","index":2,"total":3}
 *   event: done      data: {"content":"处理后的 Markdown…"}
 *   event: failed    data: {"message":"可读的失败原因"}
 * </pre>
 */
@Slf4j
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiController {

    private final AgentService agentService;
    private final AgentSessionService sessionService;
    private final SkillService skillService;

    /**
     * 流式润色的工作线程池。
     * <p>
     * 必须另起线程：SseEmitter 只有在控制器方法**返回之后**才能开始推送事件，
     * 若在方法内同步跑完再用 emitter，客户端要等全部处理完才收到第一批数据，进度就失去意义了。
     * 用单线程是刻意的——同时只跑一个润色任务，避免多份长文请求把 AI 配额和本机资源吃满；
     * 排在后面的请求会等前一个结束（前端也只有一个按钮，正常不会并发）。
     * 守护线程：进程退出时不阻塞关闭。
     */
    private final ExecutorService polishStreamPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-polish-stream");
        t.setDaemon(true);
        return t;
    });

    /** Chat must not wait behind a long polish task; bound both workers and queued requests. */
    private final ExecutorService chatStreamPool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(24), r -> {
                Thread thread = new Thread(r, "ai-chat-stream");
                thread.setDaemon(true);
                return thread;
            });
    private final ScheduledExecutorService chatHeartbeats = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "ai-chat-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    @PreDestroy
    void shutdownStreamPool() {
        polishStreamPool.shutdownNow();
        chatStreamPool.shutdownNow();
        chatHeartbeats.shutdownNow();
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", agentService.isConfigured());
        m.put("model", agentService.model());
        // 整篇重写的字数上限（超过就走"分节融入"）。**下发给前端**是刻意的：
        // 阈值只有这一个来源，前端不用把这个常量抄一份（抄了就会各自漂移）。
        m.put("mergeMaxChars", AgentService.MERGE_MAX_CHARS);
        return Result.ok(m);
    }

    /** 连接自检：可用未保存的表单值直接试（字段为空则用当前生效配置） */
    @PostMapping("/test")
    public Result<String> test(@RequestBody(required = false) AiTestRequest req) {
        if (req == null) {
            return Result.ok(agentService.testConnection());
        }
        return Result.ok(agentService.testConnection(
                req.getBaseUrl(), req.getApiKey(), req.getModel(),
                parseInt(req.getMaxTokens()), parseDouble(req.getTemperature()),
                req.getThinking(), req.getReasoningEffort()));
    }

    private static Integer parseInt(String s) {
        try {
            return s == null || s.isBlank() ? null : Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double parseDouble(String s) {
        try {
            return s == null || s.isBlank() ? null : Double.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @PostMapping("/polish")
    public Result<String> polish(@Valid @RequestBody AiPolishRequest req) {
        return Result.ok(agentService.polish(req.getText(), req.getMode()));
    }

    /**
     * 流式版本：分段进度 + 最终结果。
     * <p>
     * 超时必须显式放大：SseEmitter 默认 30s 就会断开，而本工程一轮润色预算到 270s、
     * 单次 HTTP 超时 300s，这里取 320s 留出收尾余量。
     */
    @PostMapping(value = "/polish-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter polishStream(@Valid @RequestBody AiPolishRequest req) {
        SseEmitter emitter = new SseEmitter(320_000L);

        polishStreamPool.execute(ModelUsageRun.wrap("format".equals(req.getMode()) ? "整理笔记格式" : "润色笔记", () -> {
            try {
                String out = agentService.polish(req.getText(), req.getMode(), new AgentService.ChunkListener() {
                    @Override
                    public void onStart(int total) {
                        send(emitter, "progress", Map.of("stage", "start", "total", total));
                    }

                    @Override
                    public void onChunk(int index, int total) {
                        send(emitter, "progress", Map.of("stage", "chunk", "index", index, "total", total));
                    }
                });
                send(emitter, "done", Map.of("content", out == null ? "" : out));
            } catch (Exception e) {
                // 失败也要作为事件推给前端：流已经 200 建立了，没法再用 HTTP 状态表达错误
                String msg = e.getMessage() == null ? "AI 服务异常" : e.getMessage();
                log.warn("流式润色失败: {}", msg);
                send(emitter, "failed", Map.of("message", msg));
            } finally {
                emitter.complete();
            }
        }));

        return emitter;
    }

    /**
     * 推一个 SSE 事件。发送失败通常意味着客户端已断开（切页 / 取消），
     * 此时静默丢弃即可——本次任务会在预算耗尽或跑完后自然结束。
     */
    private static void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (Exception ignored) {
            // 客户端断开，忽略
        }
    }

    /**
     * 把智能体的回答**融入当前笔记**（流式）：产出的是"完整的新正文"，由用户在编辑器里预览后替换。
     *
     * <p>为什么也是流式：这是一次整篇重写，思考型模型单次可能 1~3 分钟；没有进度条用户会以为卡死了。
     * <p>为什么不做成自动保存：AI 只交候选正文，**提交决定留给用户**（点「替换正文」→ 点「保存」）。
     */
    @PostMapping(value = "/note-merge-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter noteMergeStream(@Valid @RequestBody NoteMergeRequest req) {
        SseEmitter emitter = new SseEmitter(320_000L);

        polishStreamPool.execute(ModelUsageRun.wrap("融入笔记", () -> {
            try {
                // 整篇一次，所以只有"开始"这一个进度点（前端据此显示不确定态 + 已用时间）
                send(emitter, "progress", Map.of("stage", "start", "total", 1));
                String out = agentService.mergeIntoNote(req.getTitle(), req.getNote(),
                        req.getQuestion(), req.getAnswer());
                send(emitter, "done", Map.of("content", out == null ? "" : out));
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "AI 服务异常" : e.getMessage();
                log.warn("融入笔记失败: {}", msg);
                send(emitter, "failed", Map.of("message", msg));
            } finally {
                emitter.complete();
            }
        }));

        return emitter;
    }

    /**
     * 「分节融入」第一步：长笔记只给大纲，让模型选定目标小节。
     *
     * <p>不进 SSE：输出只有一行 JSON，但要等一次模型调用（思考型模型可能几十秒），
     * 所以走普通 JSON 接口 + 前端统一超时，不用为它再开一条流。
     */
    @PostMapping("/note-merge-locate")
    public Result<Map<String, Object>> noteMergeLocate(@Valid @RequestBody NoteMergeLocateRequest req) {
        var location = new LinkedHashMap<>(agentService.locateMergeSection(
                req.getTitle(), req.getOutline(), req.getQuestion(), req.getAnswer()));
        location.put("usageOperationId", ModelUsageRun.currentOrNew("融入笔记").id());
        return Result.ok(location);
    }

    /**
     * 「分节融入」第二步：只改写被选中的那一节（流式）。
     *
     * <p>产出的是**这一节的正文**（不含标题行），由前端按区间贴回正文并预览 ——
     * 整篇的其它部分不经过模型，也不会被改动。这是"长笔记也能融入"的落地方式：
     * 输出量由这一节决定，与整篇多长无关。
     */
    @PostMapping(value = "/note-merge-section-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter noteMergeSectionStream(@Valid @RequestBody NoteMergeSectionRequest req) {
        SseEmitter emitter = new SseEmitter(320_000L);
        String mode = StringUtils.hasText(req.getMode()) ? req.getMode().trim() : "rewrite";

        polishStreamPool.execute(ModelUsageRun.wrap("融入笔记", () -> {
            try {
                // 只改一节，同样只有一个进度点（前端显示不确定态 + 已用时间）
                send(emitter, "progress", Map.of("stage", "start", "total", 1));
                String out = agentService.mergeIntoSection(req.getTitle(), req.getOutline(), req.getHeading(),
                        req.getSection(), req.getQuestion(), req.getAnswer(), mode);
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("content", out == null ? "" : out);
                done.put("heading", req.getHeading() == null ? "" : req.getHeading());
                done.put("mode", mode);
                send(emitter, "done", done);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "AI 服务异常" : e.getMessage();
                log.warn("分节融入失败: {}", msg);
                send(emitter, "failed", Map.of("message", msg));
            } finally {
                emitter.complete();
            }
        }));

        return emitter;
    }

    @PostMapping("/chat")
    public Result<AiChatVO> chat(@Valid @RequestBody AiChatRequest req) {
        return Result.ok(agentService.chat(req));
    }

    /** POST/fetch SSE: session → progress(upsert by id) → result, or error. No Result envelope. */
    @PostMapping(value = "/chat-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody AiChatRequest req, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(AgentService.CHAT_ROUND_BUDGET_MS + 60_000L);
        AtomicBoolean connected = new AtomicBoolean(true);
        ScheduledFuture<?> heartbeat = chatHeartbeats.scheduleAtFixedRate(() -> {
            if (!connected.get()) return;
            try { emitter.send(SseEmitter.event().comment("keep-alive")); }
            catch (Exception ignored) { connected.set(false); }
        }, 0, 10, TimeUnit.SECONDS);
        Runnable close = () -> {
            connected.set(false);
            heartbeat.cancel(false);
        };
        emitter.onCompletion(close);
        emitter.onTimeout(() -> { close.run(); emitter.complete(); });
        emitter.onError(error -> close.run());
        try {
            chatStreamPool.execute(ModelUsageRun.wrap("智能体对话", () -> {
                try {
                    AiChatVO answer = agentService.chat(req, new AgentService.ChatListener() {
                        @Override public void onSession(String sessionId) {
                            sendChat(emitter, connected, "session", Map.of("sessionId", sessionId));
                        }
                        @Override public void onProgress(Map<String, Object> progress) {
                            sendChat(emitter, connected, "progress", progress);
                        }
                    });
                    sendChat(emitter, connected, "result", answer);
                } catch (Exception failure) {
                    log.warn("流式对话未完成: {}", failure.getClass().getSimpleName());
                    sendChat(emitter, connected, "error", Map.of("message", chatFailureMessage(failure)));
                } finally {
                    close.run();
                    emitter.complete();
                }
            }));
        } catch (RejectedExecutionException full) {
            sendChat(emitter, connected, "error", Map.of("message", "当前处理中的对话较多，请稍后重试。本次消息尚未开始处理。"));
            close.run();
            emitter.complete();
        }
        return emitter;
    }

    private static void sendChat(SseEmitter emitter, AtomicBoolean connected, String event, Object data) {
        if (!connected.get()) return;
        try { emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON)); }
        catch (Exception ignored) { connected.set(false); }
        // A disconnected browser must not undo approvals or interrupt the final history save.
    }

    private static String chatFailureMessage(Exception failure) {
        if (failure instanceof AgentService.ChatBusyException) return failure.getMessage();
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        if (message.contains("未配置") || message.contains("没有配置")) return "请先在设置中配置可用的对话模型，再重新发送。";
        if (message.contains("超时") || message.toLowerCase(java.util.Locale.ROOT).contains("timeout"))
            return "本轮处理超时，已整理的工作记忆、处理过程和待确认改动会保留在会话中。可以继续同一任务。";
        return "本轮未能完成，请稍后继续。已完成的过程和待确认改动会保留在会话中。";
    }

    /**
     * 会话回看：把事件日志投影成「气泡列表」返回。
     * <p>
     * 界面刷新后靠它把对话恢复出来 —— 否则会出现「模型记得上一轮、面板却是空的」这种不一致。
     */
    @GetMapping("/sessions/{id}")
    public Result<Map<String, Object>> session(@PathVariable String id) {
        AgentSession s = sessionService.get(id);
        if (s == null) {
            return Result.error(404, "会话不存在");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", s.getId());
        m.put("title", s.getTitle());
        m.put("noteId", s.getNoteId());
        m.put("messages", sessionService.messagesForDisplay(id));
        // 未处理的待确认操作也要带回去：否则刷新页面后那些"待确认"就永远没法点了
        m.put("pendingActions", sessionService.pendingActions(id).stream()
                .map(AgentSessionService::actionBrief).toList());
        return Result.ok(m);
    }

    /**
     * 技能清单：润色 / 整理格式的提示词现在来自 {@code skills/<id>/SKILL.md}，
     * 设置面板据此显示"当前生效的是哪个文件、多少字"。
     * <p>
     * 刻意做成只读：技能是磁盘上的文件，改它就该用编辑器改文件（能进版本库、能 diff），
     * 而不是在设置面板里再留一个可编辑的副本 —— 那正是之前两个框被填进同一份文档的成因。
     */
    @GetMapping("/skills")
    public Result<Map<String, Object>> skills() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("skills", skillService.list());
        m.put("polishSkill", SkillService.SKILL_POLISH);
        m.put("beautifySkill", SkillService.SKILL_BEAUTIFY);
        return Result.ok(m);
    }

    /**
     * 上传 / 替换一个技能：把上传的文本写成 {@code skills/<id>/SKILL.md}。
     * <p>
     * 元数据（frontmatter）默认沿用原值，只有上传内容自带 frontmatter 或显式传了字段时才覆盖 ——
     * 这样"只换提示词"不会把 {@code applies_to} / {@code min_ratio} 一起丢掉。
     * 覆盖前旧版本会备份到 {@code skills/.history/<id>/}。
     *
     * @param id   技能目录名（新名即新建技能）
     * @param body content 必填；name / description / appliesTo / minRatio 可选
     */
    @PutMapping("/skills/{id}")
    public Result<SkillService.SkillInfo> saveSkill(@PathVariable String id,
                                                    @RequestBody Map<String, Object> body) {
        String content = body.get("content") == null ? "" : String.valueOf(body.get("content"));
        Map<String, String> over = new LinkedHashMap<>();
        putIfPresent(over, "name", body.get("name"));
        putIfPresent(over, "description", body.get("description"));
        putIfPresent(over, "applies_to", body.get("appliesTo"));
        putIfPresent(over, "min_ratio", body.get("minRatio"));
        return Result.ok(skillService.save(id, content, over));
    }

    private void putIfPresent(Map<String, String> target, String key, Object v) {
        if (v != null && StringUtils.hasText(String.valueOf(v))) {
            target.put(key, String.valueOf(v));
        }
    }

    /** Query an action without repeating approval or exposing its stored tool arguments. */
    @GetMapping("/actions/{id}")
    public Result<Map<String, Object>> actionStatus(@PathVariable Long id) {
        return Result.ok(agentService.pendingActionStatus(id));
    }

    /** 确认执行一个待确认的写操作（在此之前数据库零改动） */
    @PostMapping("/actions/{id}/approve")
    public Result<Map<String, Object>> approveAction(@PathVariable Long id) {
        return Result.ok(agentService.executePendingAction(id));
    }

    /** 取消一个待确认的写操作：什么都不执行 */
    @PostMapping("/actions/{id}/reject")
    public Result<Void> rejectAction(@PathVariable Long id) {
        agentService.rejectPendingAction(id);
        return Result.ok();
    }

    /** 清空一个会话（含事件） */
    @DeleteMapping("/sessions/{id}")
    public Result<Void> deleteSession(@PathVariable String id) {
        sessionService.delete(id);
        return Result.ok();
    }
}
