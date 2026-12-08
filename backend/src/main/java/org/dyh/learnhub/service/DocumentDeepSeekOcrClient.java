package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelRouting;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** DeepSeek OCR wire protocol using an assigned OCR profile and its credentials. */
@Service
@Slf4j
public class DocumentDeepSeekOcrClient {
    public static final String PURPOSE = "rich_layout_recognition";
    public static final long MAX_FILE_BYTES = 100L * 1024 * 1024;
    public static final int MAX_PAGES = 1_000;
    static final int MAX_RESPONSE_BYTES = 24 * 1024 * 1024;
    private static final int MAX_PAGE_TEXT_CHARS = 1_000_000;
    private static final URI ENDPOINT = URI.create("https://api.deepseek.com/v1/tools/ocr");
    private static final Duration MAX_TIMEOUT = Duration.ofSeconds(180);
    private static final Set<String> EXTENSIONS = Set.of("pdf", "doc", "docx", "ppt", "pptx",
            "png", "jpg", "jpeg", "jfif", "webp", "gif", "bmp", "tif", "tiff");
    private static final String MISSING_PROFILE =
            "请在「设置 → 模型 → OCR 模型」配置云端 OCR 档案。可使用 DeepSeek 官方地址或兼容服务地址及对应的 API Key。";

    private final OcrModelRouting routing;
    private final HttpClient http;
    private final ModelUsageService usage;
    private final ObjectReader json = new ObjectMapper().reader()
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public DocumentDeepSeekOcrClient(OcrModelRouting routing) {
        this(routing, (ModelUsageService) null);
    }

    @Autowired
    public DocumentDeepSeekOcrClient(OcrModelRouting routing, ModelUsageService usage) {
        this(routing, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build(), usage);
    }

    DocumentDeepSeekOcrClient(OcrModelRouting routing, HttpClient http) {
        this(routing, http, null);
    }

    DocumentDeepSeekOcrClient(OcrModelRouting routing, HttpClient http, ModelUsageService usage) {
        this.routing = routing;
        this.http = http;
        this.usage = usage;
    }

    private OcrModelRouting.Endpoint target() {
        return routing.resolve(ModelRouting.TASK_OCR_CLOUD);
    }

    public record Page(int index, String text, String finishReason) { }

    public record Result(List<Page> pages) { }

    /** A known size refusal before recognition starts. */
    public static final class FileTooLarge extends IllegalStateException {
        public FileTooLarge() { super("DeepSeek OCR 原件超过 100 MiB"); }
    }

    private static final class ResponseTooLarge extends IOException { }

    private static final class UploadReplay extends IOException {
        private UploadReplay() { super("DeepSeek OCR 原件已提交，无法自动重发"); }
    }

    /** Merely resolves credentials. No document or probe request leaves LearnHub. */
    public Map<String, Object> capabilities() {
        try {
            var target = target();
            return capability(target, target == null ? MISSING_PROFILE : "");
        } catch (IllegalStateException invalid) {
            return capability(null, invalid.getMessage());
        }
    }

    private static Map<String, Object> capability(OcrModelRouting.Endpoint target, String reason) {
        boolean available = target != null;
        boolean official = !available || isOfficialEndpoint(uploadEndpoint(target.base()));
        return Map.of("configured", available, "available", available, "reason", reason, "purpose", PURPOSE,
                "profile", available ? target.label() : "", "official", official,
                "providerLabel", official ? "DeepSeek 官方 OCR" : "兼容 DeepSeek 协议的 OCR 服务");
    }

    public Result recognize(Path source, String extension, Duration remaining) {
        if (remaining == null || remaining.isNegative() || remaining.isZero())
            throw new IllegalStateException("DeepSeek OCR 任务时间预算已耗尽");
        if (Thread.currentThread().isInterrupted())
            throw new IllegalStateException("已中断等待 DeepSeek OCR 结果");
        var target = target();
        if (target == null) throw new IllegalStateException(MISSING_PROFILE);

        Duration timeout = remaining.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : remaining;
        HttpRequest request = uploadRequest(source, extension, target, timeout);
        boolean officialDeepSeek = isOfficialEndpoint(request.uri());
        long started = System.nanoTime();
        long requestBytes = request.bodyPublisher().orElseThrow().contentLength();
        var receivedStatus = new AtomicInteger();
        var pending = http.sendAsync(request, headers -> {
            int status = headers.statusCode();
            receivedStatus.set(status);
            return new LimitedBody(status == 200 ? HttpResponse.BodySubscribers.ofByteArray()
                    : HttpResponse.BodySubscribers.replacing(new byte[0]));
        });
        JsonNode body = null;
        BigDecimal costCny = null;
        try {
            HttpResponse<byte[]> response = pending.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) throw exchangeFailure(response.statusCode(), requestBytes, started, null);
            body = readResponse(response.body());
            Result result = parse(body);
            if (officialDeepSeek) costCny = DeepSeekPricing.ocrCost(result.pages().size());
            return result;
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("已中断等待 DeepSeek OCR 结果");
        } catch (TimeoutException timeoutFailure) {
            pending.cancel(true);
            throw exchangeFailure(receivedStatus.get(), requestBytes, started, timeoutFailure);
        } catch (ExecutionException failed) {
            pending.cancel(true);
            throw exchangeFailure(receivedStatus.get(), requestBytes, started, failed.getCause());
        } finally {
            if (usage != null) usage.recordResponse("云端 OCR", target.label(),
                    target.model().isBlank() ? PURPOSE : target.model(), body, officialDeepSeek, costCny);
        }
    }

    private enum ExchangeFailure {
        HTTP_STATUS(""),
        RESPONSE_TOO_LARGE("DeepSeek OCR 响应超过 " + (MAX_RESPONSE_BYTES / (1024 * 1024)) + " MiB 处理上限"),
        UPLOAD_REPLAY("DeepSeek OCR 连接中断，原件已尝试发送，未自动重发"),
        DNS("DeepSeek OCR 服务地址解析失败，请检查网络或档案中的服务地址"),
        TLS("DeepSeek OCR TLS 连接失败，请检查网络或 HTTPS 配置"),
        CONNECT("无法连接 DeepSeek OCR 服务，请检查网络或代理"),
        TIMEOUT("DeepSeek OCR 请求超时，请缩小文件范围后重试"),
        NO_RESPONSE("DeepSeek OCR 连接中断，未收到服务端响应"),
        INCOMPLETE_RESPONSE("DeepSeek OCR 响应读取中断，未收到完整识别结果");

        private final String message;

        ExchangeFailure(String message) { this.message = message; }
    }

    private static IllegalStateException exchangeFailure(int status, long requestBytes, long started, Throwable failure) {
        ExchangeFailure kind = status == 0 ? ExchangeFailure.NO_RESPONSE : ExchangeFailure.INCOMPLETE_RESPONSE;
        Throwable cause = failure;
        if (status != 0 && status != 200) kind = ExchangeFailure.HTTP_STATUS;
        else {
            for (int depth = 0; cause != null && depth < 8; depth++) {
                var known = classify(cause);
                if (known != null) {
                    kind = known;
                    break;
                }
                var next = cause.getCause();
                if (next == null || next == cause) break;
                cause = next;
            }
        }
        log.warn("DeepSeek OCR exchange failed: reason={} httpStatus={} requestBytes={} elapsedMs={} causeType={}",
                kind, status, requestBytes, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                cause == null ? "none" : cause.getClass().getSimpleName());
        return kind == ExchangeFailure.HTTP_STATUS ? httpFailure(status) : new IllegalStateException(kind.message);
    }

    private static ExchangeFailure classify(Throwable failure) {
        return switch (failure) {
            case ResponseTooLarge ignored -> ExchangeFailure.RESPONSE_TOO_LARGE;
            case UploadReplay ignored -> ExchangeFailure.UPLOAD_REPLAY;
            case UnknownHostException ignored -> ExchangeFailure.DNS;
            case UnresolvedAddressException ignored -> ExchangeFailure.DNS;
            case SSLException ignored -> ExchangeFailure.TLS;
            case HttpConnectTimeoutException ignored -> ExchangeFailure.CONNECT;
            case ConnectException ignored -> ExchangeFailure.CONNECT;
            case NoRouteToHostException ignored -> ExchangeFailure.CONNECT;
            case HttpTimeoutException ignored -> ExchangeFailure.TIMEOUT;
            case TimeoutException ignored -> ExchangeFailure.TIMEOUT;
            default -> null;
        };
    }

    private static boolean isOfficialBase(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value.strip());
            return "https".equalsIgnoreCase(uri.getScheme()) && ENDPOINT.getHost().equalsIgnoreCase(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean isOfficialEndpoint(URI uri) {
        return isOfficialBase(uri.toString()) && ENDPOINT.getRawPath().equals(uri.getRawPath());
    }

    private static URI uploadEndpoint(URI base) {
        String path = base.getRawPath();
        if (path.endsWith("/v1/tools/ocr/")) {
            String uri = base.toString();
            return URI.create(uri.substring(0, uri.length() - 1));
        }
        return base.resolve(path.endsWith("/v1/") ? "tools/ocr" : "v1/tools/ocr");
    }

    private static HttpRequest uploadRequest(Path source, String extension, OcrModelRouting.Endpoint target, Duration timeout) {
        String ext = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        if (!EXTENSIONS.contains(ext)) throw new IllegalArgumentException("DeepSeek OCR 不支持此文件格式");
        if (source == null || !Files.isRegularFile(source))
            throw new IllegalArgumentException("待上传的 DeepSeek OCR 原件不存在");
        String uploadExt = "jfif".equals(ext) ? "jpg" : ext;
        String boundary = "LearnHub-" + UUID.randomUUID();
        String before = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\n"
                + PURPOSE + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"document."
                + uploadExt + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
        String after = "\r\n--" + boundary + "--\r\n";
        try {
            long size = Files.size(source);
            if (size > MAX_FILE_BYTES) throw new FileTooLarge();
            if (size == 0) throw new IllegalArgumentException("DeepSeek OCR 原件为空");
            var body = HttpRequest.BodyPublishers.concat(
                    HttpRequest.BodyPublishers.ofString(before, StandardCharsets.US_ASCII),
                    HttpRequest.BodyPublishers.ofFile(source),
                    HttpRequest.BodyPublishers.ofString(after, StandardCharsets.US_ASCII));
            var request = HttpRequest.newBuilder(uploadEndpoint(target.base())).timeout(timeout)
                    .header("Accept", "application/json")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary);
            target.authenticate(request);
            return request.POST(uploadOnce(body)).build();
        } catch (IOException failed) {
            throw new IllegalStateException("无法读取待上传的 DeepSeek OCR 原件");
        }
    }

    /** A submitted upload can be billed even when the receiving connection is lost. */
    private static HttpRequest.BodyPublisher uploadOnce(HttpRequest.BodyPublisher publisher) {
        var started = new AtomicBoolean();
        return HttpRequest.BodyPublishers.fromPublisher(subscriber -> {
            if (started.compareAndSet(false, true)) {
                publisher.subscribe(subscriber);
                return;
            }
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long count) { }
                @Override public void cancel() { }
            });
            subscriber.onError(new UploadReplay());
        }, publisher.contentLength());
    }

    private JsonNode readResponse(byte[] response) {
        try {
            return json.readTree(response);
        } catch (IOException invalid) {
            throw invalidResponse();
        }
    }

    private Result parse(JsonNode body) {
        if (body == null || !body.isObject()) throw invalidResponse();
        // The service may return a business error after sending HTTP 200 and keep-alive newlines.
        if (body.hasNonNull("error")) throw new IllegalStateException("DeepSeek OCR 未完成识别，请检查文件或稍后重试");
        JsonNode count = body.path("page_count");
        JsonNode pages = body.path("pages");
        if (!"ocr.result".equals(body.path("object").asText()) || !PURPOSE.equals(body.path("purpose").asText())
                || !count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 1
                || count.intValue() > MAX_PAGES || !pages.isArray() || pages.size() != count.intValue())
            throw invalidResponse();

        var result = new ArrayList<Page>(pages.size());
        for (int i = 0; i < pages.size(); i++) {
            JsonNode entry = pages.get(i);
            JsonNode index = entry.path("index");
            JsonNode text = entry.path("text");
            String finishReason = entry.path("finish_reason").asText();
            if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() != i
                    || !text.isTextual() || text.textValue().length() > MAX_PAGE_TEXT_CHARS
                    || !"stop".equals(finishReason) && !"length".equals(finishReason))
                throw invalidResponse();
            result.add(new Page(i, text.textValue(), finishReason));
        }
        return new Result(List.copyOf(result));
    }

    private static IllegalStateException invalidResponse() {
        return new IllegalStateException("DeepSeek OCR 响应结构或页数无效");
    }

    private static IllegalStateException httpFailure(int status) {
        if (status == 413) return new FileTooLarge();
        return new IllegalStateException(switch (status) {
            case 400 -> "DeepSeek OCR 无法识别该原件，请检查格式或文件密码";
            case 401, 403 -> "DeepSeek OCR 鉴权失败，请检查所用档案的 API Key";
            case 402 -> "DeepSeek OCR 账户余额不足";
            case 408, 504 -> "DeepSeek OCR 请求超时，请缩小文件范围后重试";
            case 429, 503 -> "DeepSeek OCR 服务繁忙，请稍后重试";
            default -> "DeepSeek OCR 请求失败（HTTP " + status + "）";
        });
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate;
        private Flow.Subscription subscription;
        private int bytes;

        private LimitedBody(HttpResponse.BodySubscriber<byte[]> delegate) { this.delegate = delegate; }

        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes) {
                    delegate.onError(new ResponseTooLarge());
                    subscription.cancel();
                    return;
                }
                bytes += buffer.remaining();
            }
            delegate.onNext(buffers);
        }

        @Override public void onError(Throwable failed) { delegate.onError(failed); }

        @Override public void onComplete() { delegate.onComplete(); }
    }
}
