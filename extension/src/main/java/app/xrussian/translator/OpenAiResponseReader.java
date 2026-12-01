package app.xrussian.translator;

import org.json.JSONObject;
import org.json.JSONArray;
import org.json.JSONTokener;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;

/** Bounded Responses transport decoding. Only an actual terminal event can prove success. */
final class OpenAiResponseReader {
    private OpenAiResponseReader() { }
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final Set<String> KNOWN_CODES = new HashSet<>(Arrays.asList(
        "subscription_sharing_usage_limit_exceeded", "subscription_sharing_usage_unavailable",
        "subscription_sharing_user_unavailable", "subscription_sharing_user_not_eligible",
        "subscription_sharing_route_not_supported", "subscription_sharing_invalid_user",
        "subscription_sharing_unsupported_capability", "chatpass_v2_scope_not_authorized",
        "chatpass_v2_invalid_authorization_context", "rate_limit_exceeded", "insufficient_quota",
        "invalid_token", "authentication_error", "invalid_api_key", "access_denied",
        "permission_denied", "insufficient_scope", "model_not_found", "server_error",
        "internal_error", "invalid_request_error", "unsupported_parameter", "unsupported_value", "invalid_value",
        "content_policy_violation", "overloaded_error"));

    static ChatGptProvider.Completed read(ChatGptProvider.HttpResponse response, String expectedModel) throws Exception {
        response.bodyShape = response.body == null ? "empty" : "unknown";
        if (response.body == null) throw failure(response, "OpenAI вернул пустой ответ.", "INVALID_RESPONSE");
        BufferedReader reader = new BufferedReader(new InputStreamReader(new BoundedStream(response.body),
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)));
        try {
            StringBuilder data = new StringBuilder(); String event = ""; boolean first = true, recognized = false, content = false;
            Events events = new Events();
            String row;
            while ((row = reader.readLine()) != null) {
                if (first) { first = false; if (!row.isEmpty() && row.charAt(0) == '\ufeff') row = row.substring(1); }
                if (!row.trim().isEmpty()) content = true;
                if (!recognized && data.length() == 0 && event.isEmpty() && !row.trim().isEmpty()) {
                    String shape = row.trim();
                    if (shape.charAt(0) == '<') { response.bodyShape = "html"; throw failure(response, "OpenAI вернул страницу вместо ответа.", "INVALID_RESPONSE"); }
                    if (shape.charAt(0) == '{') {
                        response.bodyShape = "json";
                        StringBuilder json = new StringBuilder(row).append('\n'); char[] chunk = new char[8192]; int count;
                        while ((count = reader.read(chunk)) != -1) json.append(chunk, 0, count);
                        ChatGptProvider.Completed completed = event(response, object(json.toString(), response), "", expectedModel, events);
                        if (completed != null) return completed;
                        throw failure(response, "OpenAI не подтвердил завершение перевода.", "INCOMPLETE_RESPONSE");
                    }
                }
                if (row.isEmpty()) {
                    if (data.length() > 0) {
                        data.setLength(data.length() - 1);
                        String payload = data.toString(); data.setLength(0);
                        if ("[DONE]".equals(payload)) throw failure(response, "OpenAI не подтвердил завершение перевода.", "INCOMPLETE_RESPONSE");
                        ChatGptProvider.Completed completed = event(response, object(payload, response), event, expectedModel, events);
                        if (completed != null) return completed;
                    }
                    event = "";
                } else if (row.charAt(0) == ':') {
                    recognized = true; response.bodyShape = "sse";
                } else {
                    int colon = row.indexOf(':');
                    String name = colon < 0 ? row : row.substring(0, colon);
                    String value = colon < 0 ? "" : row.substring(colon + 1);
                    if (!value.isEmpty() && value.charAt(0) == ' ') value = value.substring(1);
                    if ("data".equals(name)) { recognized = true; response.bodyShape = "sse"; data.append(value).append('\n'); }
                    else if ("event".equals(name)) { recognized = true; response.bodyShape = "sse"; event = value; }
                    else if ("id".equals(name) || "retry".equals(name)) { recognized = true; response.bodyShape = "sse"; }
                    // SSE comments and unknown fields do not modify the event payload.
                }
            }
            // At EOF the SSE spec discards an unterminated event, even if its JSON happened to parse.
            if (!content) response.bodyShape = "empty";
            throw failure(response, recognized ? "Соединение прервалось до завершения перевода." : "OpenAI вернул неожиданный формат ответа.",
                recognized ? "INCOMPLETE_RESPONSE" : "INVALID_RESPONSE");
        } catch (TooLarge oversized) {
            throw failure(response, "Ответ OpenAI слишком большой.", "INVALID_RESPONSE");
        } catch (CharacterCodingException malformed) {
            throw failure(response, "OpenAI вернул некорректный UTF-8.", "INVALID_RESPONSE");
        } catch (TranslationException typed) {
            if (typed.status != 0) throw typed;
            throw new TranslationException(typed.getMessage(), typed.code, response.status, typed.retryAt);
        }
    }

    private static JSONObject object(String text, ChatGptProvider.HttpResponse response) throws TranslationException {
        try {
            JSONTokener tokener = new JSONTokener(text);
            Object value = tokener.nextValue();
            if (!(value instanceof JSONObject) || tokener.nextClean() != 0) throw new IllegalArgumentException();
            return (JSONObject) value;
        } catch (Exception invalid) { throw failure(response, "OpenAI вернул некорректное событие.", "INVALID_RESPONSE"); }
    }

    private static ChatGptProvider.Completed event(ChatGptProvider.HttpResponse response, JSONObject value,
                                                   String eventName, String expectedModel, Events events) throws Exception {
        String type = value.opt("type") instanceof String ? value.optString("type") : "";
        if (!eventName.isEmpty() && !"message".equals(eventName) && !eventName.equals(type))
            throw failure(response, "Тип события OpenAI не совпал.", "INVALID_RESPONSE");
        JSONObject terminal = value.optJSONObject("response");
        boolean explicitError = value.has("error") && !value.isNull("error") ||
            terminal != null && terminal.has("error") && !terminal.isNull("error") ||
            type.isEmpty() && (value.has("detail") && !value.isNull("detail") || value.has("code"));
        if (explicitError || "error".equals(type) || "response.failed".equals(type) || "response.incomplete".equals(type))
            throw eventFailure(response, value, type);
        if ("response.created".equals(type) || "response.in_progress".equals(type)) {
            if (terminal == null) throw failure(response, "OpenAI вернул некорректное событие.", "INVALID_RESPONSE");
            events.identity(response, terminal.opt("id"));
        }
        if ("response.output_item.done".equals(type)) events.item(response, value);
        if ("response.completed".equals(type)) {
            if (terminal == null) throw failure(response, "OpenAI не подтвердил завершение перевода.", "INCOMPLETE_RESPONSE");
            events.identity(response, terminal.opt("id"));
            JSONArray output = terminal.optJSONArray("output");
            if (output != null && output.length() == 0 && !events.items.isEmpty()) {
                // Some direct streams finalize their messages in done items and leave terminal
                // output empty. Keep the actual terminal id/model/status/effort for verification.
                JSONObject stitched = new JSONObject(terminal.toString()); JSONArray items = new JSONArray();
                for (JSONObject item : events.items.values()) items.put(item);
                stitched.put("output", items); return ChatGptProvider.completed(stitched, expectedModel);
            }
            return ChatGptProvider.completed(terminal, expectedModel);
        }
        if (type.isEmpty()) throw failure(response, "OpenAI не прислал событие завершения.", "INVALID_RESPONSE");
        return null; // Progress, text deltas and done items alone never constitute a translation.
    }

    private static final class Events {
        String responseId;
        final TreeMap<Integer, JSONObject> items = new TreeMap<>();
        final TreeMap<Integer, JSONObject> seenItems = new TreeMap<>();
        void identity(ChatGptProvider.HttpResponse response, Object value) throws TranslationException {
            if (value == null || value == JSONObject.NULL) return;
            if (!(value instanceof String) || ((String)value).isEmpty() || ((String)value).length() > 512)
                throw failure(response, "OpenAI не подтвердил запрос.", "INVALID_RESPONSE");
            if (responseId != null && !responseId.equals(value))
                throw failure(response, "OpenAI изменил идентификатор ответа.", "RESPONSE_MISMATCH");
            responseId = (String)value;
        }
        void item(ChatGptProvider.HttpResponse response, JSONObject event) throws TranslationException {
            Object index = event.opt("output_index");
            if (!(index instanceof Number)) throw failure(response, "OpenAI вернул некорректный индекс ответа.", "INVALID_RESPONSE");
            double number = ((Number)index).doubleValue();
            if (!Double.isFinite(number) || number < 0 || number >= 256 || number != Math.floor(number))
                throw failure(response, "OpenAI вернул некорректный индекс ответа.", "INVALID_RESPONSE");
            JSONObject item = event.optJSONObject("item");
            if (item == null || !(item.opt("type") instanceof String))
                throw failure(response, "OpenAI вернул некорректный элемент ответа.", "INVALID_RESPONSE");
            JSONObject previous = seenItems.get((int)number);
            if (previous != null && !previous.toString().equals(item.toString()))
                throw failure(response, "OpenAI изменил завершённый элемент ответа.", "INVALID_RESPONSE");
            seenItems.put((int)number, item);
            if (!"message".equals(item.optString("type"))) return;
            if (!"completed".equals(item.optString("status")) || !"assistant".equals(item.optString("role")))
                throw failure(response, "OpenAI не завершил перевод.", "INCOMPLETE_RESPONSE");
            JSONArray content = item.optJSONArray("content");
            if (content == null || content.length() == 0) throw failure(response, "OpenAI не вернул перевод.", "INVALID_RESPONSE");
            for (int i = 0; i < content.length(); i++) {
                JSONObject part = content.optJSONObject(i);
                if (part == null || !"output_text".equals(part.optString("type")) || !(part.opt("text") instanceof String))
                    throw failure(response, "OpenAI не вернул перевод.", "INVALID_RESPONSE");
            }
            items.put((int)number, item);
        }
    }

    private static TranslationException eventFailure(ChatGptProvider.HttpResponse response, JSONObject value, String type) {
        captureErrorMetadata(response, value);
        JSONObject terminal = value.optJSONObject("response"), error = value.optJSONObject("error");
        if (error == null && terminal != null) error = terminal.optJSONObject("error");
        if (error == null) error = value.optJSONObject("detail");
        Object candidate = error == null ? value.opt("code") : error.opt("code");
        if (!(candidate instanceof String) && value.opt("error") instanceof String) candidate = value.opt("error");
        String code = sanitizeErrorCode(candidate);
        if ("OPENAI_RESPONSE_ERROR".equals(code) && ("response.failed".equals(type) || "response.incomplete".equals(type))) code = "INCOMPLETE_RESPONSE";
        String message = "subscription_sharing_usage_limit_exceeded".equals(code)
            ? "Достигнут лимит ChatGPT для этого приложения. Проверьте настройки использования ChatGPT."
            : "subscription_sharing_user_not_eligible".equals(code)
            ? "ChatGPT plan недоступен для выбранной учётной записи или рабочего пространства."
            : "subscription_sharing_usage_unavailable".equals(code) || "subscription_sharing_user_unavailable".equals(code)
            ? "Сервис ChatGPT временно недоступен. Повторите позже."
            : "subscription_sharing_unsupported_capability".equals(code)
            ? "Luna Light недоступна через это подключение ChatGPT."
            : "OpenAI не завершил перевод.";
        return failure(response, message, code);
    }

    /** A server field is not permission to persist arbitrary strings as public diagnostics. */
    static String sanitizeErrorCode(Object value) {
        return value instanceof String && KNOWN_CODES.contains(value) ? (String)value : "OPENAI_RESPONSE_ERROR";
    }

    /** Keep structural admission evidence, never raw error messages, validation inputs or context. */
    static void captureErrorMetadata(ChatGptProvider.HttpResponse response, JSONObject value) {
        JSONObject error = value.optJSONObject("error"), terminal = value.optJSONObject("response");
        if (error == null && terminal != null) error = terminal.optJSONObject("error");
        if (error == null) error = value.optJSONObject("detail");
        if (error == null && (value.has("param") || value.has("code"))) error = value;
        if (error != null) {
            response.errorParam = RequestDiagnostic.safeParam(error.opt("param"));
            response.errorType = RequestDiagnostic.safeType(error.opt("type"));
            return;
        }
        JSONArray validation = value.optJSONArray("detail");
        if (validation == null) return;
        for (int index = 0; index < Math.min(validation.length(), 32); index++) {
            JSONObject item = validation.optJSONObject(index);
            if (item == null) continue;
            JSONArray location = item.optJSONArray("loc");
            String param = locationParam(location);
            if (param == null) continue;
            response.errorParam = param;
            response.errorType = RequestDiagnostic.safeType(item.opt("type"));
            return;
        }
    }
    private static String locationParam(JSONArray location) {
        if (location == null || location.length() > 8) return null;
        StringBuilder path = new StringBuilder();
        for (int index = 0; index < location.length(); index++) {
            Object part = location.opt(index);
            if (part instanceof Number) continue;
            if (!(part instanceof String)) return null;
            if (index == 0 && "body".equals(part)) continue;
            if (path.length() > 0) path.append('.');
            path.append((String)part);
        }
        return RequestDiagnostic.safeParam(path.toString());
    }

    private static TranslationException failure(ChatGptProvider.HttpResponse response, String message, String code) {
        return new TranslationException(message, code, response.status, 0);
    }
    private static final class TooLarge extends IOException { }
    private static final class BoundedStream extends FilterInputStream {
        private int received;
        BoundedStream(InputStream input) { super(input); }
        private void count(int size) throws TooLarge { if (size > 0 && (received += size) > MAX_BODY) throw new TooLarge(); }
        @Override public int read() throws IOException { int value = in.read(); if (value >= 0) count(1); return value; }
        @Override public int read(byte[] bytes, int start, int size) throws IOException {
            int value = in.read(bytes, start, Math.min(size, MAX_BODY - received + 1)); count(value); return value;
        }
    }
}
