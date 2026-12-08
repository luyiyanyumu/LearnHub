package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Exchanges bounded, typed jobs with the local CLI. The web server has no checkout or shell access. */
@Service
public class SourceWorkspaceBridge {
    private static final Duration LEASE = Duration.ofSeconds(15);
    private static final Duration JOB_TIMEOUT = Duration.ofSeconds(35);
    private static final int MAX_JOBS = 12;
    private static final int MAX_PATCH_BYTES = 2 * 1024 * 1024;
    private static final int MAX_RESULT_BYTES = 256 * 1024;
    private static final Set<String> SHELLS = Set.of("bash", "powershell", "cmd");
    private static final Set<String> TERMINAL_OPERATIONS = Set.of("status", "diff", "version");
    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{32,256}");
    private static final Pattern UUID_FORMAT = Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    private static final Pattern HEAD_FORMAT = Pattern.compile("(?:[a-f0-9]{40}|[a-f0-9]{64})");

    private final ObjectMapper json;
    private final byte[] token;
    private final LongSupplier clock;
    private final Duration jobTimeout;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private Worker worker;

    private record Worker(String id, String name, String head, List<String> shells, long seenAt) {}

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final Worker worker;
        final String operation;
        final ObjectNode payload;
        final CompletableFuture<ObjectNode> result = new CompletableFuture<>();
        boolean delivered;

        Job(Worker worker, String operation, ObjectNode payload) {
            this.worker = worker;
            this.operation = operation;
            this.payload = payload;
        }
    }

    @Autowired
    public SourceWorkspaceBridge(ObjectMapper json, @Value("${learnhub.source-worker-token:}") String token) {
        this(json, token, System::nanoTime, JOB_TIMEOUT);
    }

    SourceWorkspaceBridge(ObjectMapper json, String token, LongSupplier clock, Duration jobTimeout) {
        this.json = json;
        this.token = token != null && TOKEN_FORMAT.matcher(token).matches()
                ? token.getBytes(StandardCharsets.US_ASCII) : new byte[0];
        this.clock = clock;
        this.jobTimeout = jobTimeout;
    }

    public boolean authenticates(String header) {
        if (token.length == 0 || header == null || !header.startsWith("Bearer ") || header.length() > 263) return false;
        return MessageDigest.isEqual(token, header.substring(7).getBytes(StandardCharsets.UTF_8));
    }

    public synchronized ObjectNode status() {
        Worker current = liveWorker();
        ObjectNode out = json.createObjectNode().put("configured", token.length > 0).put("available", current != null);
        if (current != null) {
            out.put("workerId", current.id()).put("workspace", current.name()).put("head", current.head());
            current.shells().forEach(out.putArray("shells")::add);
        } else {
            out.putArray("shells");
        }
        return out;
    }

    /** One poll both refreshes the lease and claims at most one job. Claimed writes are never requeued. */
    public synchronized ObjectNode poll(JsonNode request) {
        fields(request, "workerId", "head", "workspace", "shells");
        String id = identifier(request, "workerId");
        String head = head(request);
        String name = text(request, "workspace", 180);
        if (name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("工作副本名称无效");
        var shells = new LinkedHashSet<String>();
        var reported = request.path("shells");
        if (!reported.isArray() || reported.size() > SHELLS.size()) throw new IllegalArgumentException("终端类型无效");
        for (JsonNode shell : reported) {
            String value = shell.asText("");
            if (!SHELLS.contains(value) || !shells.add(value)) throw new IllegalArgumentException("终端类型无效");
        }
        Worker current = liveWorker();
        if (current != null && !id.equals(current.id())
                || jobs.values().stream().anyMatch(job -> !id.equals(job.worker.id()) && job.delivered && !job.result.isDone())) {
            throw new IllegalStateException("已有一个本地源码工作副本连接");
        }
        worker = new Worker(id, name, head, List.copyOf(shells), clock.getAsLong());
        for (Job job : jobs.values()) {
            if (job.delivered || !id.equals(job.worker.id())) continue;
            job.delivered = true;
            var response = json.createObjectNode().put("jobId", job.id).put("operation", job.operation);
            response.set("payload", job.payload);
            return response;
        }
        return null;
    }

    public synchronized boolean complete(JsonNode request) {
        fields(request, "workerId", "jobId", "result");
        String id = identifier(request, "workerId");
        Job job = jobs.get(identifier(request, "jobId"));
        if (job == null || !job.delivered || !id.equals(job.worker.id())) return false;
        JsonNode result = request.path("result");
        if (!(result instanceof ObjectNode output) || !output.path("ok").isBoolean()
                || bytes(output.toString()) > MAX_RESULT_BYTES) {
            throw new IllegalArgumentException("工作副本回执无效");
        }
        job.result.complete(output.deepCopy());
        return true;
    }

    public ObjectNode execute(String operation, JsonNode payload, String expectedWorkerId) {
        validate(operation, payload, expectedWorkerId);
        Job job;
        synchronized (this) {
            Worker current = liveWorker();
            if (current == null) throw new IllegalStateException("本地源码工作副本未连接，请先启动 LearnHub CLI 工作进程");
            if (expectedWorkerId != null && !current.id().equals(expectedWorkerId))
                throw new IllegalStateException("本地工作副本连接已变化，请重新生成源码预览");
            if ("apply".equals(operation) && !current.head().equals(payload.path("head").asText()))
                throw new IllegalStateException("本地工作副本基线已变化，请重新生成源码预览");
            if ("terminal".equals(operation) && !current.shells().contains(payload.path("shell").asText()))
                throw new IllegalArgumentException("所选终端在当前工作副本上不可用");
            if (jobs.size() >= MAX_JOBS) throw new IllegalStateException("本地工作副本正在处理其他任务，请稍后再试");
            job = new Job(current, operation, ((ObjectNode) payload).deepCopy());
            jobs.put(job.id, job);
        }
        try {
            ObjectNode result = job.result.get(jobTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return result.put("workerId", job.worker.id()).put("workspace", job.worker.name());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable(job);
        } catch (TimeoutException | ExecutionException error) {
            throw unavailable(job);
        } finally {
            synchronized (this) { jobs.remove(job.id); }
        }
    }

    private synchronized IllegalStateException unavailable(Job job) {
        boolean uncertain = "apply".equals(job.operation) && job.delivered;
        return new IllegalStateException(uncertain
                ? "工作副本已接收补丁，但写入回执未返回。请先查看 Git 差异，再决定是否生成新预览"
                : "本地源码工作副本在等待时间内没有完成这项操作");
    }

    private Worker liveWorker() {
        return worker != null && clock.getAsLong() - worker.seenAt() < LEASE.toNanos() ? worker : null;
    }

    private static void validate(String operation, JsonNode payload, String expectedWorkerId) {
        switch (operation) {
            case "list" -> {
                fields(payload, "prefix", "limit");
                if (payload.has("prefix") && (!payload.path("prefix").isTextual()
                        || payload.path("prefix").textValue().length() > 512)) invalid();
                positive(payload, "limit", 300);
            }
            case "read" -> {
                fields(payload, "path", "start", "lines");
                text(payload, "path", 512);
                positive(payload, "start", Integer.MAX_VALUE);
                positive(payload, "lines", 200);
            }
            case "terminal" -> {
                fields(payload, "shell", "operation");
                if (!SHELLS.contains(text(payload, "shell", 24))
                        || !TERMINAL_OPERATIONS.contains(text(payload, "operation", 24))) invalid();
            }
            case "check" -> {
                fields(payload, "patch");
                patch(payload);
            }
            case "apply" -> {
                fields(payload, "patch", "head", "fingerprints");
                patch(payload);
                head(payload);
                var fingerprints = payload.path("fingerprints");
                if (expectedWorkerId == null || !UUID_FORMAT.matcher(expectedWorkerId).matches()
                        || !fingerprints.isObject() || fingerprints.isEmpty() || fingerprints.size() > 300
                        || bytes(fingerprints.toString()) > 120_000) invalid();
            }
            default -> throw new IllegalArgumentException("源码工作副本不支持此操作");
        }
    }

    private static void fields(JsonNode request, String... allowed) {
        if (request == null || !request.isObject()) invalid();
        Set<String> keys = Set.of(allowed);
        request.fieldNames().forEachRemaining(key -> { if (!keys.contains(key)) invalid(); });
    }

    private static void positive(JsonNode payload, String key, int max) {
        JsonNode value = payload.path(key);
        if (!value.isMissingNode() && (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < 1 || value.intValue() > max)) invalid();
    }

    private static void patch(JsonNode payload) {
        if (bytes(text(payload, "patch", MAX_PATCH_BYTES)) > MAX_PATCH_BYTES) invalid();
    }

    private static String text(JsonNode request, String key, int max) {
        JsonNode value = request.path(key);
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > max) invalid();
        return value.textValue();
    }

    private static String identifier(JsonNode request, String field) {
        String value = text(request, field, 36);
        if (!UUID_FORMAT.matcher(value).matches()) invalid();
        return value;
    }

    private static String head(JsonNode request) {
        String value = text(request, "head", 64);
        if (!HEAD_FORMAT.matcher(value).matches()) invalid();
        return value;
    }

    private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    private static void invalid() { throw new IllegalArgumentException("源码工作副本参数无效"); }
}
