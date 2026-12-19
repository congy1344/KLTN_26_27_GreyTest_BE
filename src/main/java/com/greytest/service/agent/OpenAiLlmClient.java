package com.greytest.service.agent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * LLM client that calls an OpenAI-compatible Chat Completions API.
 */
@Service
@ConditionalOnProperty(prefix = "llm", name = "provider", havingValue = "openai")
public class OpenAiLlmClient implements LlmClient {

    private static final int ERROR_BODY_LIMIT = 500;
    private static final long RATE_LIMIT_COOLDOWN_MILLIS = 5_000L;
    private static final long KEY_EXHAUSTED_COOLDOWN_MILLIS = 10L * 60_000L;

    private record KeyCooldown(long untilMillis, boolean exhausted, String message) {}

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String apiKey;
    private volatile List<String> apiKeys;
    private volatile long keyGeneration = 0L;
    private final java.util.concurrent.ConcurrentMap<String, KeyCooldown> keyCooldowns =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger keyIndex = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile boolean runtimeKeysConfigured = false;
    private volatile String model;
    private final double temperature;
    private final int maxTokens;
    private final Duration timeout;
    private final URI endpoint;
    private final boolean jsonMode;
    private final LlmUsageRecorder usageRecorder;

    @Autowired
    public OpenAiLlmClient(
            ObjectMapper objectMapper,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.openai-model:${llm.model:gpt-4o-mini}}") String model,
            @Value("${llm.temperature:0.3}") double temperature,
            @Value("${llm.max-tokens:4096}") int maxTokens,
            @Value("${llm.timeout-seconds:180}") long timeoutSeconds,
            @Value("${llm.openai-url:https://api.openai.com/v1/chat/completions}") String endpoint,
            @Value("${llm.openai-json-mode:true}") boolean jsonMode,
            ObjectProvider<LlmUsageRecorder> usageRecorderProvider) {
        this(
                objectMapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeoutSeconds)).build(),
                apiKey,
                model,
                temperature,
                maxTokens,
                Duration.ofSeconds(timeoutSeconds),
                URI.create(endpoint),
                jsonMode,
                usageRecorderProvider.getIfAvailable(LlmUsageRecorder::noop));
    }

    OpenAiLlmClient(
            ObjectMapper objectMapper,
            HttpClient httpClient,
            String apiKey,
            String model,
            double temperature,
            int maxTokens,
            Duration timeout,
            URI endpoint) {
        this(objectMapper, httpClient, apiKey, model, temperature, maxTokens, timeout, endpoint,
                true, LlmUsageRecorder.noop());
    }

    OpenAiLlmClient(
            ObjectMapper objectMapper,
            HttpClient httpClient,
            String apiKey,
            String model,
            double temperature,
            int maxTokens,
            Duration timeout,
            URI endpoint,
            LlmUsageRecorder usageRecorder) {
        this(objectMapper, httpClient, apiKey, model, temperature, maxTokens, timeout, endpoint,
                true, usageRecorder);
    }

    OpenAiLlmClient(
            ObjectMapper objectMapper,
            HttpClient httpClient,
            String apiKey,
            String model,
            double temperature,
            int maxTokens,
            Duration timeout,
            URI endpoint,
            boolean jsonMode,
            LlmUsageRecorder usageRecorder) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.apiKey = apiKey;
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.timeout = timeout;
        this.endpoint = endpoint;
        this.jsonMode = jsonMode;
        this.usageRecorder = usageRecorder;
        this.apiKeys = (apiKey != null && !apiKey.isBlank()) ? List.of(apiKey) : List.of();
    }

    public synchronized void setApiKeys(java.util.List<String> keys) {
        this.runtimeKeysConfigured = true;
        this.keyGeneration++;
        this.keyCooldowns.clear();
        this.apiKeys = keys == null
                ? List.of()
                : keys.stream()
                        .filter(k -> k != null && !k.isBlank())
                        .distinct()
                        .toList();
    }

    public java.util.List<String> getApiKeys() {
        return apiKeys;
    }

    public void setModel(String model) {
        if (model != null && !model.isBlank()) {
            this.model = model.trim();
        }
    }

    public String getModel() {
        return this.model;
    }

    private List<String> snapshotKeys() {
        List<String> current = apiKeys;
        if (!current.isEmpty()) {
            return current;
        }
        return (!runtimeKeysConfigured && apiKey != null && !apiKey.isBlank())
                ? List.of(apiKey)
                : List.of();
    }

    private void recordCooldown(long generation, String key, KeyCooldown next) {
        if (generation != keyGeneration) return;
        synchronized (this) {
            if (generation != keyGeneration) return;
            keyCooldowns.merge(key, next, (prev, curr) -> {
                long now = System.currentTimeMillis();
                if (prev.exhausted() && !curr.exhausted() && prev.untilMillis() > now) {
                    return prev;
                }
                return prev.untilMillis() >= curr.untilMillis() ? prev : curr;
            });
        }
    }

    private void clearCooldown(long generation, String key) {
        if (generation != keyGeneration) return;
        synchronized (this) {
            if (generation == keyGeneration) {
                keyCooldowns.remove(key);
            }
        }
    }

    @Override
    public String complete(String prompt) {
        return complete(prompt, new LlmRequestOptions(maxTokens));
    }

    @Override
    public String complete(String prompt, LlmRequestOptions options) {
        long generation;
        List<String> keys;
        synchronized (this) {
            generation = keyGeneration;
            keys = snapshotKeys();
        }
        if (keys.isEmpty()) {
            throw new LlmResponseException("LLM_API_KEY chưa được cấu hình.");
        }
        String body = requestBody(prompt, options);
        boolean multiKey = keys.size() > 1;
        int startIndex = Math.floorMod(keyIndex.getAndIncrement(), keys.size());
        long earliestRetryableCooldown = Long.MAX_VALUE;
        String lastRetryableMessage = null;
        String lastExhaustedMessage = null;

        for (int offset = 0; offset < keys.size(); offset++) {
            String activeKey = keys.get((startIndex + offset) % keys.size());
            long now = System.currentTimeMillis();
            if (multiKey) {
                KeyCooldown cooldown = keyCooldowns.get(activeKey);
                if (cooldown != null && cooldown.untilMillis() > now) {
                    if (cooldown.exhausted()) {
                        lastExhaustedMessage = cooldown.message();
                    } else {
                        earliestRetryableCooldown = Math.min(earliestRetryableCooldown, cooldown.untilMillis());
                        lastRetryableMessage = cooldown.message();
                    }
                    continue;
                }
            }
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + activeKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            try {
                long startedAt = System.nanoTime();
                HttpResponse<String> response = LlmHttpTransport.send(httpClient, request, timeout);
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    clearCooldown(generation, activeKey);
                    JsonNode root = responseRoot(response.body());
                    String output = "";
                    try {
                        JsonNode choice = root.path("choices").path(0);
                        output = choice.path("message").path("content").asText("");
                        if ("length".equals(choice.path("finish_reason").asText())) {
                            throw new LlmResponseException.OutputTruncated("OpenAI đã cắt output vì đạt giới hạn max tokens.");
                        }
                        output = outputText(response.body());
                        return output;
                    } finally {
                        usageRecorder.record(
                                prompt,
                                output,
                                "openai",
                                root.path("model").asText(model),
                                LlmTokenUsage.fromOpenAi(root, prompt, output),
                                Duration.ofNanos(System.nanoTime() - startedAt).toMillis());
                    }
                }
                String message = "OpenAI API lỗi HTTP " + status + ": " + snippet(response.body());
                boolean creditOrBudgetExhausted = (status == 429 && isInsufficientQuota(response.body()))
                        || status == 402
                        || (status == 403 && isQuotaOrBudgetError(response.body()));
                boolean authFailed = status == 401;
                if (creditOrBudgetExhausted || authFailed) {
                    String detail = (authFailed
                            ? "API key LLM không hợp lệ. "
                            : "Tài khoản LLM đã hết credit (insufficient_quota). ") + message;
                    if (multiKey) {
                        recordCooldown(generation, activeKey, new KeyCooldown(
                                System.currentTimeMillis() + KEY_EXHAUSTED_COOLDOWN_MILLIS, true, detail));
                        lastExhaustedMessage = detail;
                        continue;
                    }
                    if (creditOrBudgetExhausted) {
                        // Hết credit là lỗi vĩnh viễn: retry chỉ tốn thời gian, vẫn tính là lỗi provider để hoàn lượt gọi.
                        throw new LlmResponseException(detail,
                                null, false, 0, LlmResponseException.ErrorClassification.PROVIDER_UNAVAILABLE);
                    }
                    throw new LlmResponseException(message, false);
                }
                if (status == 429) {
                    long retryAfter = LlmHttpTransport.retryAfterMillis(response);
                    if (multiKey) {
                        long until = System.currentTimeMillis() + Math.max(retryAfter, RATE_LIMIT_COOLDOWN_MILLIS);
                        recordCooldown(generation, activeKey, new KeyCooldown(until, false, message));
                        earliestRetryableCooldown = Math.min(earliestRetryableCooldown, until);
                        lastRetryableMessage = message;
                        continue;
                    }
                    throw LlmResponseException.provider(message, null, retryAfter);
                }
                if (status >= 500) {
                    throw LlmResponseException.provider(message, null, LlmHttpTransport.retryAfterMillis(response));
                }
                throw new LlmResponseException(message, false);
            } catch (IOException exception) {
                throw LlmResponseException.provider("Không gọi được OpenAI API: " + exception.getMessage(), exception, 0);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new LlmResponseException("Bi gian doan khi goi OpenAI API.", exception);
            }
        }
        if (lastRetryableMessage != null) {
            long remainingCooldown = Math.max(earliestRetryableCooldown - System.currentTimeMillis(), 0);
            throw LlmResponseException.provider(lastRetryableMessage, null, remainingCooldown);
        }
        if (lastExhaustedMessage != null) {
            throw new LlmResponseException(lastExhaustedMessage,
                    null, false, 0, LlmResponseException.ErrorClassification.PROVIDER_UNAVAILABLE);
        }
        throw new LlmResponseException("Không có OpenAI API key khả dụng.");
    }

    private boolean isReasoningModel(String modelName) {
        if (modelName == null) return false;
        String m = modelName.toLowerCase();
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4");
    }

    private String requestBody(String prompt, LlmRequestOptions options) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", model);
        var messages = root.putArray("messages");
        String prefix = String.join("", options.cacheablePrefixes());
        if ("gpt-6-luna".equals(model) && !prefix.isEmpty() && prompt.startsWith(prefix)) {
            // Chỉ cache phần dùng chung; không ghi lại suffix thay đổi ở mỗi batch/retry.
            root.putObject("prompt_cache_options").put("mode", "explicit");
            for (String part : options.cacheablePrefixes()) {
                var text = messages.addObject().put("role", "user").putArray("content").addObject();
                text.put("type", "text").put("text", part);
                text.putObject("prompt_cache_breakpoint").put("mode", "explicit");
            }
            messages.addObject().put("role", "user").put("content", prompt.substring(prefix.length()));
        } else if (model != null && model.startsWith("claude") && !prefix.isEmpty() && prompt.startsWith(prefix)) {
            // Claude qua proxy tương thích OpenAI: prefix chỉ gồm phần ổn định giữa các batch (hướng dẫn, policy theo chủ đề;
            // source cắt theo batch nằm sau prefix) nên đánh dấu cache_control cho từng prefix (≤ 4 breakpoint của Anthropic).
            var parts = messages.addObject().put("role", "user").putArray("content");
            for (String part : options.cacheablePrefixes()) {
                parts.addObject().put("type", "text").put("text", part)
                        .putObject("cache_control").put("type", "ephemeral");
            }
            parts.addObject().put("type", "text").put("text", prompt.substring(prefix.length()));
        } else {
            messages.addObject().put("role", "user").put("content", prompt);
        }
        if (!isReasoningModel(model)) {
            root.put("temperature", temperature);
        }
        if ("gpt-6-luna".equals(model) || isReasoningModel(model)) {
            // Luna và reasoning models (o1, o3-mini) dùng max_completion_tokens thay vì max_tokens.
            root.put("max_completion_tokens", options.maxTokens());
            if ("gpt-6-luna".equals(model)) {
                root.put("reasoning_effort", "none");
            }
        } else {
            root.put("max_tokens", options.maxTokens());
        }
        if (jsonMode && options.responseSchema() != null && model != null && model.startsWith("gpt")) {
            // Structured Outputs strict của OpenAI: output luôn khớp schema stage, bỏ được lượt sửa do JSON sai schema.
            var format = root.putObject("response_format").put("type", "json_schema").putObject("json_schema");
            format.put("name", options.schemaName()).put("strict", true).set("schema", options.responseSchema());
        } else if (jsonMode) {
            root.putObject("response_format").put("type", "json_object");
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException exception) {
            throw new LlmResponseException("Không tạo được request OpenAI.", exception);
        }
    }

    private boolean isInsufficientQuota(String responseBody) {
        try {
            JsonNode error = objectMapper.readTree(responseBody == null ? "" : responseBody).path("error");
            String type = error.path("type").asText("").toLowerCase(java.util.Locale.ROOT);
            String code = error.path("code").asText("").toLowerCase(java.util.Locale.ROOT);
            if ("insufficient_quota".equals(type) || "insufficient_quota".equals(code)) {
                return true;
            }
            if ("rate_limit_exceeded".equals(code) || "rate_limit_exceeded".equals(type)
                    || "requests".equals(type) || "tokens".equals(type)) {
                return false;
            }
        } catch (JsonProcessingException ignored) {
            // Proxy có thể trả thông báo plain-text thay vì JSON chuẩn OpenAI.
        }
        return isQuotaOrBudgetError(responseBody);
    }

    private boolean isQuotaOrBudgetError(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) return false;
        String lower = responseBody.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("insufficient_quota")
                || lower.contains("insufficient_balance")
                || lower.contains("exceeded your current quota")
                || lower.contains("spend limit")
                || lower.contains("spending limit")
                || lower.contains("billing hard limit")
                || lower.contains("credit balance")
                || lower.contains("quota exceeded");
    }

    private JsonNode responseRoot(String responseBody) {
        try {
            return objectMapper.readTree(responseBody);
        } catch (JsonProcessingException exception) {
            throw LlmResponseException.provider("OpenAI response không phải JSON hợp lệ.", exception, 0);
        }
    }

    private String outputText(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String outputText = root.path("choices").path(0).path("message").path("content").asText("");
            if (outputText.isBlank()) outputText = root.path("output_text").asText("");
            if (!outputText.isBlank()) return outputText;
            throw LlmResponseException.provider("OpenAI response không có text output.", null, 0);
        } catch (JsonProcessingException exception) {
            throw LlmResponseException.provider("OpenAI response không phải JSON hợp lệ.", exception, 0);
        }
    }

    private String snippet(String body) {
        if (body == null) return "";
        String sanitized = body.replaceAll("(?i)(api[-_ ]?key|authorization|token|password)\\s*[:=]\\s*[\\\"']?[^,\\\"'\\s}]+", "$1=[redacted]")
                .replaceAll("[\\r\\n\\t]+", " ");
        if (sanitized.length() <= ERROR_BODY_LIMIT) return sanitized;
        return sanitized.substring(0, ERROR_BODY_LIMIT) + "...";
    }
}
