package app.xrussian.translator;

import org.json.JSONObject;
import java.util.Arrays;
import java.util.Locale;

/** Failed request metadata only. No credentials, post text, raw headers or response body. */
public final class RequestDiagnostic {
    public final String provider;
    public final String endpoint, method, contentType, bodyShape, errorCode, errorParam, errorType, requestId, requestedModel, requestedEffort, requestedServiceTier;
    public final int httpStatus;
    public final long observedAt, durationMs;

    RequestDiagnostic(String endpoint, String method, int status, String type, String shape, String code,
                      String id, long time, long duration) {
        this(endpoint, method, status, type, shape, code, id, time, duration, ChatGptProvider.SERVICE_TIER, null, null);
    }
    RequestDiagnostic(String endpoint, String method, int status, String type, String shape, String code,
                      String id, long time, long duration, String param, String errorType) {
        this(endpoint, method, status, type, shape, code, id, time, duration, ChatGptProvider.SERVICE_TIER, param, errorType);
    }
    private RequestDiagnostic(String endpoint, String method, int status, String type, String shape, String code,
                      String id, long time, long duration, String tier, String param, String serverType) {
        if (!(ChatGptProvider.RESOURCE + "/responses").equals(endpoint)
            && !(ChatGptProvider.RESOURCE + "/models").equals(endpoint)) throw new IllegalArgumentException("Invalid diagnostic endpoint");
        this.endpoint = endpoint;
        this.method = endpoint.endsWith("/responses") ? "POST" : "GET";
        if (!this.method.equals(method)) throw new IllegalArgumentException("Invalid diagnostic method");
        httpStatus = status >= 100 && status <= 599 ? status : 0;
        contentType = mediaType(type);
        bodyShape = Arrays.asList("unread", "sse", "json", "html", "empty", "unknown").contains(shape) ? shape : "unknown";
        errorCode = code != null && code.matches("[A-Za-z0-9_.-]{1,100}") ? code : "REQUEST_FAILED";
        errorParam = safeParam(param); errorType = safeType(serverType);
        requestId = id != null && (id.matches("req_[A-Za-z0-9]{6,64}")
            || id.matches("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) ? id : null;
        requestedModel = endpoint.endsWith("/responses") ? ChatGptProvider.MODEL : null;
        requestedEffort = requestedModel == null ? null : "low";
        requestedServiceTier = requestedModel != null && ("fast".equals(tier) || "priority".equals(tier)) ? tier : null;
        provider = "priority".equals(tier) || "fast".equals(tier) ? "chatgpt-speed" : "chatgpt";
        observedAt = Math.max(1, time); durationMs = Math.max(0, duration);
    }
    RequestDiagnostic forProfile(boolean speed) {
        return new RequestDiagnostic(endpoint, method, httpStatus, "missing".equals(contentType) ? null : contentType,
            bodyShape, errorCode, requestId, observedAt, durationMs, speed ? "priority" : null, errorParam, errorType);
    }
    // Fixed request-field/type names are safe diagnostics. Arbitrary server strings may echo a post or credential.
    static String safeParam(Object raw) {
        return raw instanceof String && Arrays.asList("model", "service_tier", "reasoning", "reasoning.effort", "instructions",
            "input", "input.role", "input.content", "store", "stream", "tools", "tool_choice", "text", "text.format",
            "background", "conversation", "max_output_tokens", "max_tool_calls", "metadata", "moderation", "multi_agent",
            "prompt", "prompt_cache_retention", "safety_identifier", "temperature", "top_logprobs", "top_p", "truncation", "user",
            "previous_response_id").contains(raw) ? (String)raw : null;
    }
    static String safeType(Object raw) {
        return raw instanceof String && Arrays.asList("invalid_request_error", "authentication_error", "permission_error",
            "server_error", "rate_limit_error", "insufficient_quota", "literal_error", "enum", "value_error", "type_error.enum",
            "missing", "extra_forbidden", "string_type", "list_type", "dict_type", "json_invalid").contains(raw) ? (String)raw : null;
    }
    static String mediaType(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "missing";
        String type = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return Arrays.asList("text/event-stream", "application/json", "text/plain", "text/html", "application/octet-stream").contains(type) ? type : "other";
    }
    public JSONObject toJson() {
        JSONObject value = new JSONObject();
        try { value.put("provider", provider).put("endpoint", endpoint).put("method", method).put("httpStatus", httpStatus)
            .put("contentType", contentType).put("bodyShape", bodyShape).put("errorCode", errorCode).put("errorParam", errorParam)
            .put("errorType", errorType).put("requestId", requestId)
            .put("requestedModel", requestedModel).put("requestedEffort", requestedEffort).put("requestedServiceTier", requestedServiceTier)
            .put("observedAt", observedAt).put("durationMs", durationMs); }
        catch (Exception ignored) { } return value;
    }
    public static RequestDiagnostic read(JSONObject value) {
        if (value == null || !("chatgpt".equals(value.optString("provider")) || "chatgpt-speed".equals(value.optString("provider"))) || value.optLong("observedAt") <= 0) return null;
        try {
            String type = value.optString("contentType");
            RequestDiagnostic result = new RequestDiagnostic(value.getString("endpoint"), value.getString("method"), value.optInt("httpStatus"),
                "missing".equals(type) ? null : type, value.optString("bodyShape"), value.optString("errorCode"), value.optString("requestId", null),
                value.optLong("observedAt"), value.optLong("durationMs"), value.optString("requestedServiceTier", null),
                value.optString("errorParam", null), value.optString("errorType", null));
            if (!Arrays.asList("missing", "other", "text/event-stream", "application/json", "text/plain", "text/html", "application/octet-stream").contains(type)) return null;
            return result;
        } catch (Exception invalid) { return null; }
    }
}
