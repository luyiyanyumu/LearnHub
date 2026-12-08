package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.dyh.learnhub.service.DeepSeekPricing;
import org.dyh.learnhub.service.ModelUsageService;

import java.net.URI;
import java.time.Instant;

/** One usage entry for a logical HTTP invocation, including a retry or multiple SSE frames. */
public final class ModelUsageCapture implements AutoCloseable {
    private static final long LAST_ISO_EPOCH_SECOND = 253_402_300_799L;
    private final ModelUsageService service;
    private final String operation;
    private final String profile;
    private final String model;
    private final boolean officialDeepSeek;
    private Instant requestStarted;
    private Instant responseCreated;
    private Long promptTokens;
    private Long completionTokens;
    private Long totalTokens;
    private Long cacheHitTokens;
    private Long cacheMissTokens;

    ModelUsageCapture(ModelUsageService service, String fallbackOperation, String profile, String model) {
        this(service, fallbackOperation, profile, model, false);
    }

    public static ModelUsageCapture forChat(ModelUsageService service, String fallbackOperation, String profile,
                                           String model, URI endpoint) {
        return new ModelUsageCapture(service, fallbackOperation, profile, model,
                DeepSeekPricing.isOfficial(endpoint.toString()));
    }

    private ModelUsageCapture(ModelUsageService service, String fallbackOperation, String profile, String model,
                              boolean officialDeepSeek) {
        this.service = service;
        this.operation = ModelUsageContext.currentOperation(fallbackOperation);
        this.profile = profile;
        this.model = model;
        this.officialDeepSeek = officialDeepSeek;
        requestStarted();
    }

    void requestStarted() {
        if (officialDeepSeek) requestStarted = Instant.now();
    }

    public void accept(JsonNode response) {
        if (response == null) return;
        if (officialDeepSeek && responseCreated == null) {
            Long created = count(response.path("created"));
            if (created != null && created > 0 && created <= LAST_ISO_EPOCH_SECOND) {
                responseCreated = Instant.ofEpochSecond(created);
            }
        }
        JsonNode usage = response.path("usage");
        if (!usage.isObject()) return;
        Long prompt = count(usage.path("prompt_tokens"));
        Long completion = count(usage.path("completion_tokens"));
        Long total = count(usage.path("total_tokens"));
        if (prompt != null || completion != null || total != null) {
            promptTokens = prompt;
            completionTokens = completion;
            totalTokens = total;
            if (officialDeepSeek) {
                cacheHitTokens = count(usage.path("prompt_cache_hit_tokens"));
                if (cacheHitTokens == null) cacheHitTokens = count(usage.path("prompt_tokens_details").path("cached_tokens"));
                cacheMissTokens = count(usage.path("prompt_cache_miss_tokens"));
            }
        }
    }

    void acceptEmbedding(JsonNode response, boolean ollama) {
        accept(response);
        if (ollama && response != null) {
            Long prompt = count(response.path("prompt_eval_count"));
            if (prompt != null) {
                promptTokens = prompt;
                totalTokens = prompt;
            }
        }
        // The provider returns numeric vectors, with token use on the input side only.
        if (completionTokens == null && (promptTokens != null || totalTokens != null)) completionTokens = 0L;
    }

    private static Long count(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? value.longValue() : null;
    }

    @Override
    public void close() {
        if (service == null) return;
        if (!officialDeepSeek) {
            service.record(operation, profile, model, promptTokens, completionTokens, totalTokens);
            return;
        }
        Instant timestamp = responseCreated == null ? requestStarted : responseCreated;
        var cost = DeepSeekPricing.chatCost(model, timestamp, promptTokens, cacheHitTokens, cacheMissTokens, completionTokens);
        service.record(operation, profile, model, promptTokens, completionTokens, totalTokens, true, cost);
    }
}
