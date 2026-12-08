package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelRouting;
import org.dyh.learnhub.entity.ModelProfile;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** OCR uses typed transports. An address and its credentials stay together for a processing batch. */
@Service
public class OcrModelRouting {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal");
    private final SettingsService settings;
    private final ModelProfileService profiles;
    private final ObjectProvider<DocumentOcrClient> textOcr;
    private final ObjectProvider<DocumentStructureClient> structureOcr;
    private final ThreadLocal<Map<String, Resolved>> batch = new ThreadLocal<>();

    public OcrModelRouting(SettingsService settings, ModelProfileService profiles,
                           ObjectProvider<DocumentOcrClient> textOcr,
                           ObjectProvider<DocumentStructureClient> structureOcr) {
        this.settings = settings;
        this.profiles = profiles;
        this.textOcr = textOcr;
        this.structureOcr = structureOcr;
    }

    record Endpoint(URI base, String key, String label, String model) {
        Endpoint(URI base, String key, String label) { this(base, key, label, ""); }

        void authenticate(HttpRequest.Builder request) {
            if (key != null && !key.isEmpty()) request.header("Authorization", "Bearer " + key);
        }

        @Override public String toString() { return "OCR endpoint"; }

        boolean isLocalSidecar(String composeService) {
            String host = base.getHost().toLowerCase(Locale.ROOT);
            return LOOPBACK_HOSTS.contains(host) || host.equals(composeService);
        }
    }

    private record Resolved(Endpoint endpoint, String error) {
        Endpoint require() {
            if (error != null) throw new IllegalStateException(error);
            return endpoint;
        }
    }

    @FunctionalInterface
    interface BatchScope extends AutoCloseable {
        @Override void close();
    }

    /** The same worker owns the scope for the whole batch, including all retries and subrequests. */
    BatchScope pinBatch() {
        if (batch.get() != null) return () -> { };
        batch.set(new HashMap<>());
        return batch::remove;
    }

    Endpoint resolve(String task) {
        var targets = batch.get();
        if (targets == null) return select(task);
        return targets.computeIfAbsent(task, key -> {
            try { return new Resolved(select(key), null); }
            catch (IllegalStateException invalid) { return new Resolved(null, invalid.getMessage()); }
        }).require();
    }

    private Endpoint select(String task) {
        String expected = ModelRouting.ocrProvider(task);
        if (expected == null) throw new IllegalArgumentException("不支持的 OCR 用途");
        String id = ModelRouting.ocrTargetId(task, settings.effective(SettingsService.modelForTaskKey(task)));
        if (ModelRouting.OCR_DISABLED.equals(id)) return null;
        try {
            return endpoint(profiles.ocrProfile(id, expected));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("当前 OCR 档案不可用，请检查档案类型、服务地址和密钥");
        }
    }

    public static void validateProfile(ModelProfile profile) { endpoint(profile); }

    private static Endpoint endpoint(ModelProfile profile) {
        if (!ModelProfileService.isOcr(profile)) throw new IllegalArgumentException("请选择 OCR 模型档案");
        String provider = profile.getProvider();
        if (!ModelProfileService.OCR_TESSERACT.equals(provider) && !ModelProfileService.OCR_PPSTRUCTURE.equals(provider)
                && !ModelProfileService.OCR_DEEPSEEK.equals(provider))
            throw new IllegalArgumentException("不支持的 OCR 服务协议");

        URI base = base(profile.getBaseUrl());
        String key = Objects.toString(profile.getApiKey(), "").strip();
        boolean cloud = ModelProfileService.OCR_DEEPSEEK.equals(provider);
        if (cloud && !"https".equalsIgnoreCase(base.getScheme())
                && !LOOPBACK_HOSTS.contains(base.getHost().toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("云端 OCR 地址需使用 HTTPS，本地调试可用回环或 Docker 主机地址");
        if ((cloud && key.isEmpty()) || key.length() > 4096 || key.chars().anyMatch(c -> c <= 32 || c >= 127))
            throw new IllegalArgumentException("OCR API Key 缺失或格式无效");
        return new Endpoint(base, key, Objects.toString(profile.getName(), ""), Objects.toString(profile.getModel(), ""));
    }

    static URI base(String value) {
        try {
            URI uri = URI.create(Objects.toString(value, "").trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535)
                throw new IllegalArgumentException();
            return URI.create(uri.toString().replaceAll("/+$", "") + "/");
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("OCR 服务需填写有效 HTTP(S) 地址，地址中不可带凭据、查询或片段");
        }
    }

    /** Sidecar probes use health only. Cloud configuration checks never upload a document or incur a charge. */
    public Map<String, Object> probe(ModelProfile profile) {
        Endpoint target = endpoint(profile);
        if (ModelProfileService.OCR_DEEPSEEK.equals(profile.getProvider()))
            return Map.of("ok", true, "ms", 0L, "validatedOnly", true,
                    "message", "已校验 OCR 配置，连接和鉴权将在首次识别时确认");

        long started = System.nanoTime();
        Map<String, Object> capability = ModelProfileService.OCR_TESSERACT.equals(profile.getProvider())
                ? textOcr.getObject().capabilities(target) : structureOcr.getObject().capabilities(target);
        return Map.of("ok", Boolean.TRUE.equals(capability.get("available")),
                "ms", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                "message", capability.get("message"));
    }
}
